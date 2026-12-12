import { dayjs } from "metabase/dayjs";

const UTC_TIMEZONE = "UTC";
const PICKER_VALUE_PATTERN =
  /^(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})$/;
const MINUTE_MS = 60 * 1000;
const MIN_NOW_MS = Date.parse("1970-01-01T00:00:01Z");
const MAX_NOW_MS = Date.parse("2038-01-19T03:14:07Z");

export const NOW_PICKER_FORMAT = "YYYY-MM-DD HH:mm:ss";

type WallTime = {
  year: number;
  month: number;
  day: number;
  hour: number;
  minute: number;
  second: number;
};

export function getNowTimezone(systemTimezone: string | undefined) {
  if (!systemTimezone) {
    return UTC_TIMEZONE;
  }
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: systemTimezone });
    return systemTimezone;
  } catch {
    return UTC_TIMEZONE;
  }
}

function getWallTime(instantMs: number, timezone: string): WallTime {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: timezone,
    hourCycle: "h23",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  }).formatToParts(new Date(instantMs));
  const getPart = (type: Intl.DateTimeFormatPartTypes) =>
    Number(parts.find((part) => part.type === type)?.value);

  return {
    year: getPart("year"),
    month: getPart("month"),
    day: getPart("day"),
    hour: getPart("hour"),
    minute: getPart("minute"),
    second: getPart("second"),
  };
}

function getWallTimeAsUtcMs({
  year,
  month,
  day,
  hour,
  minute,
  second,
}: WallTime) {
  return Date.UTC(year, month - 1, day, hour, minute, second);
}

function getTimezoneOffsetMs(instantMs: number, timezone: string) {
  const wholeSecondMs = Math.floor(instantMs / 1000) * 1000;
  return (
    getWallTimeAsUtcMs(getWallTime(wholeSecondMs, timezone)) - wholeSecondMs
  );
}

function formatWallTime({ year, month, day, hour, minute, second }: WallTime) {
  const pad = (value: number, length = 2) =>
    String(value).padStart(length, "0");
  return `${pad(year, 4)}-${pad(month)}-${pad(day)} ${pad(hour)}:${pad(minute)}:${pad(second)}`;
}

function formatInstant(instantMs: number) {
  return dayjs.utc(instantMs).format();
}

export function getNowPickerValue(
  now: string,
  systemTimezone: string | undefined,
): string | null {
  const instantMs = Date.parse(now);
  if (Number.isNaN(instantMs)) {
    return null;
  }
  return formatWallTime(getWallTime(instantMs, getNowTimezone(systemTimezone)));
}

export function getNowFromPickerValue(
  pickerValue: string,
  systemTimezone: string | undefined,
): string | null {
  const match = PICKER_VALUE_PATTERN.exec(pickerValue);
  if (match === null) {
    return null;
  }
  const [year, month, day, hour, minute, second] = match.slice(1).map(Number);
  const timezone = getNowTimezone(systemTimezone);
  const wallTimeMs = getWallTimeAsUtcMs({
    year,
    month,
    day,
    hour,
    minute,
    second,
  });
  const estimatedInstantMs =
    wallTimeMs - getTimezoneOffsetMs(wallTimeMs, timezone);
  return formatInstant(
    wallTimeMs - getTimezoneOffsetMs(estimatedInstantMs, timezone),
  );
}

export function getCurrentNow() {
  return formatInstant(Math.floor(Date.now() / MINUTE_MS) * MINUTE_MS);
}

export function isNowInRange(now: string) {
  const instantMs = Date.parse(now);
  return instantMs >= MIN_NOW_MS && instantMs <= MAX_NOW_MS;
}
