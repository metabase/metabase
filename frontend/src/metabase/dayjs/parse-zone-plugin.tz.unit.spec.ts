import { dayjs, loadDayjsLocale } from "./index";

loadDayjsLocale("fr");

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
    "reads $value as the instant its offset gives in every client timezone",
    ({ value, offset }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.toISOString()).toBe(new Date(value).toISOString());
      expect(parsed.utcOffset()).toBe(offset);
    },
  );

  it.each([
    { value: "2026-03-08T11:00:00+02:00", wallClock: "2026-03-08 11:00" },
    { value: "2026-03-28T13:45:00-12:00", wallClock: "2026-03-28 13:45" },
    { value: "2026-03-28T00:00:00+02:00", wallClock: "2026-03-28 00:00" },
  ])(
    "keeps the wall-clock time of $value near a daylight saving transition",
    ({ value, wallClock }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.format("YYYY-MM-DD HH:mm")).toBe(wallClock);
      expect(parsed.toISOString()).toBe(new Date(value).toISOString());
    },
  );

  it.each([
    { value: "2026-03-29T01:30:00+01:00" },
    { value: "2026-03-29T02:30:00+02:00" },
    { value: "2026-03-08T02:30:00-08:00" },
    { value: "2026-03-29T00:30:00-01:00" },
    { value: "1986-01-01T00:05:00+05:30" },
  ])(
    "shows $value at its written wall-clock time, which some client timezones skip",
    ({ value }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.format("YYYY-MM-DDTHH:mm:ssZ")).toBe(value);
      expect(parsed.hour(parsed.hour()).toISOString()).toBe(
        new Date(value).toISOString(),
      );
    },
  );

  it.each([
    {
      value: "2026-03-29T01:30:00+01:00",
      startOfDay: "2026-03-28T23:00:00.000Z",
      noon: "2026-03-29T11:30:00.000Z",
      endOfDay: "2026-03-29T22:59:59.999Z",
    },
    {
      value: "2026-03-29T02:30:00+02:00",
      startOfDay: "2026-03-28T22:00:00.000Z",
      noon: "2026-03-29T10:30:00.000Z",
      endOfDay: "2026-03-29T21:59:59.999Z",
    },
    {
      value: "2026-03-08T02:30:00-08:00",
      startOfDay: "2026-03-08T08:00:00.000Z",
      noon: "2026-03-08T20:30:00.000Z",
      endOfDay: "2026-03-09T07:59:59.999Z",
    },
  ])(
    "moves $value to the start of its day, noon and the end of its day in its own offset",
    ({ value, startOfDay, noon, endOfDay }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.startOf("day").toISOString()).toBe(startOfDay);
      expect(parsed.set("hour", 12).toISOString()).toBe(noon);
      expect(parsed.endOf("day").toISOString()).toBe(endOfDay);
    },
  );

  it.each([
    {
      value: "2026-03-29T02:30:00+02:00",
      startOfHour: "2026-03-29T00:00:00.000Z",
      halfHourLater: "2026-03-29T01:00:00.000Z",
      dayLater: "2026-03-30T00:30:00.000Z",
      dayLaterShown: "2026-03-30 02:30 +02:00",
    },
    {
      value: "2026-03-08T02:30:00-08:00",
      startOfHour: "2026-03-08T10:00:00.000Z",
      halfHourLater: "2026-03-08T11:00:00.000Z",
      dayLater: "2026-03-09T10:30:00.000Z",
      dayLaterShown: "2026-03-09 02:30 -08:00",
    },
    {
      value: "1986-01-01T00:05:00+05:30",
      startOfHour: "1985-12-31T18:30:00.000Z",
      halfHourLater: "1985-12-31T19:05:00.000Z",
      dayLater: "1986-01-01T18:35:00.000Z",
      dayLaterShown: "1986-01-02 00:05 +05:30",
    },
  ])(
    "adds to $value and compares it in its own offset",
    ({ value, startOfHour, halfHourLater, dayLater, dayLaterShown }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.startOf("hour").toISOString()).toBe(startOfHour);
      expect(parsed.set("minute", 0).toISOString()).toBe(startOfHour);
      expect(parsed.add(30, "minute").toISOString()).toBe(halfHourLater);
      expect(parsed.add(1, "day").toISOString()).toBe(dayLater);
      expect(parsed.add(1, "day").format("YYYY-MM-DD HH:mm Z")).toBe(
        dayLaterShown,
      );
      expect(parsed.add(30, "minute").diff(parsed, "minute")).toBe(30);
      expect(parsed.isSame(parsed, "hour")).toBe(true);
      expect(parsed.isSame(parsed, "day")).toBe(true);
    },
  );

  it.each([
    {
      value: "2026-03-29T01:30:00+01:00",
      startOfWeek: "2026-03-22T23:00:00.000Z",
    },
    {
      value: "2026-03-08T02:30:00-08:00",
      startOfWeek: "2026-03-02T08:00:00.000Z",
    },
    {
      value: "1986-01-01T00:05:00+05:30",
      startOfWeek: "1985-12-29T18:30:00.000Z",
    },
  ])(
    "keeps the locale of $value in the values derived from it",
    ({ value, startOfWeek }) => {
      const parsed = dayjs.parseZone(value).locale("fr");

      expect(parsed.add(1, "day").locale()).toBe("fr");
      expect(parsed.startOf("week").toISOString()).toBe(startOfWeek);
    },
  );

  it.each([
    { value: "2026-03-29T01:30:00+01:00" },
    { value: "2026-03-29T02:30:00+02:00" },
    { value: "2026-03-08T02:30:00-08:00" },
  ])("keeps the instant of $value in its copies", ({ value }) => {
    const parsed = dayjs.parseZone(value);
    const instant = new Date(value).toISOString();

    expect(parsed.clone().toISOString()).toBe(instant);
    expect(dayjs(parsed).toISOString()).toBe(instant);
    expect(parsed.locale("en").toISOString()).toBe(instant);
    expect(parsed.utcOffset(-360, true).toISOString()).toBe(
      new Date(`${value.slice(0, 19)}-06:00`).toISOString(),
    );
  });

  it.each([
    { value: "2026-03-29T00:00:00+02:00", date: "2026-03-29" },
    { value: "2026-09-06T00:00:00-04:00", date: "2026-09-06" },
    { value: "2026-03-08T00:00:00-05:00", date: "2026-03-08" },
    { value: "1986-01-01T00:05:00+05:30", date: "1986-01-01" },
  ])(
    "keeps the calendar date of $value, which some client timezones skip",
    ({ value, date }) => {
      expect(dayjs.parseZone(value).format("YYYY-MM-DD")).toBe(date);
    },
  );
});

describe("parse zone of strings the native date parser reads differently", () => {
  it.each([
    { value: "2026-06-15T12:00:00+02:00", isValid: true },
    { value: "ORD-2024", isValid: false },
    { value: "id-1234", isValid: false },
  ])(
    "reads $value as a valid date only when it is a timestamp",
    ({ value, isValid }) => {
      expect(dayjs.parseZone(value).isValid()).toBe(isValid);
    },
  );

  it.each([
    {
      value: "20130101 +01:00",
      instant: "2012-12-31T23:00:00.000Z",
      offset: 60,
    },
    {
      value: "20260115T100000+0200",
      instant: "2026-01-15T08:00:00.000Z",
      offset: 120,
    },
  ])(
    "reads $value, which the native date parser rejects, as the instant its offset gives",
    ({ value, instant, offset }) => {
      expect(Number.isNaN(new Date(value).getTime())).toBe(true);

      const parsed = dayjs.parseZone(value);

      expect(parsed.isValid()).toBe(true);
      expect(parsed.toISOString()).toBe(instant);
      expect(parsed.utcOffset()).toBe(offset);
    },
  );
});

describe("parse zone of values from before standard time", () => {
  it.each([
    { value: "1900-01-01T00:00:00+00:00", wallClock: "1900-01-01 00:00" },
    { value: "1800-01-01T00:00:00+00:00", wallClock: "1800-01-01 00:00" },
    { value: "1880-01-01T12:00:00-08:00", wallClock: "1880-01-01 12:00" },
    { value: "1883-11-17T11:07:00-08:00", wallClock: "1883-11-17 11:07" },
  ])(
    "keeps the wall-clock time of $value from a time when some client timezones had an offset with seconds",
    ({ value, wallClock }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.format("YYYY-MM-DD HH:mm")).toBe(wallClock);
      expect(parsed.toISOString()).toBe(new Date(value).toISOString());
    },
  );

  it("reads a value near the earliest date as the instant its offset gives", () => {
    const value = "-271821-04-21T00:00:00+00:00";

    expect(dayjs.parseZone(value).toISOString()).toBe(
      new Date(value).toISOString(),
    );
  });
});
