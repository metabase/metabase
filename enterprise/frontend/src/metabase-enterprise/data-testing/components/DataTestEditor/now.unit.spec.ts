import { getNowFromPickerValue, getNowPickerValue } from "./now";

function getInstant(value: string | null) {
  return value === null ? null : new Date(value).toISOString();
}

describe("fixed current time", () => {
  const initialBrowserTimezone = process.env.TZ;

  beforeEach(() => {
    process.env.TZ = "America/Los_Angeles";
  });

  afterEach(() => {
    if (initialBrowserTimezone === undefined) {
      delete process.env.TZ;
    } else {
      process.env.TZ = initialBrowserTimezone;
    }
  });

  it("sends the picked wall time of the system time zone, whatever the browser's daylight saving", () => {
    expect(
      getInstant(
        getNowFromPickerValue("2026-06-15 12:00:00", "America/New_York"),
      ),
    ).toBe("2026-06-15T16:00:00.000Z");
    expect(
      getInstant(
        getNowFromPickerValue("2026-03-08 03:00:00", "America/New_York"),
      ),
    ).toBe("2026-03-08T07:00:00.000Z");
  });

  it("shows a stored time as the wall time of the system time zone, whatever the browser's daylight saving", () => {
    expect(getNowPickerValue("2026-06-15T16:00:00Z", "America/New_York")).toBe(
      "2026-06-15 12:00:00",
    );
    expect(getNowPickerValue("2026-03-08T07:00:00Z", "America/New_York")).toBe(
      "2026-03-08 03:00:00",
    );
  });
});
