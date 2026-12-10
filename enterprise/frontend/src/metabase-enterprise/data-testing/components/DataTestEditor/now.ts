import { dayjs } from "metabase/dayjs";

const PICKER_FORMAT = "YYYY-MM-DD HH:mm:ss";
const UTC_TIMEZONE = "UTC";

export function getNowTimezone(systemTimezone: string | undefined) {
  if (systemTimezone == null) {
    return UTC_TIMEZONE;
  }
  try {
    dayjs().tz(systemTimezone);
    return systemTimezone;
  } catch {
    return UTC_TIMEZONE;
  }
}

export function getNowPickerValue(
  now: string,
  systemTimezone: string | undefined,
): string | null {
  const date = dayjs(now);
  if (!date.isValid()) {
    return null;
  }
  return date.tz(getNowTimezone(systemTimezone)).format(PICKER_FORMAT);
}

export function getNowFromPickerValue(
  pickerValue: string,
  systemTimezone: string | undefined,
): string | null {
  const date = dayjs.tz(
    pickerValue,
    PICKER_FORMAT,
    getNowTimezone(systemTimezone),
  );
  return date.isValid() ? date.format() : null;
}

export function getCurrentNow(systemTimezone: string | undefined) {
  return dayjs().tz(getNowTimezone(systemTimezone)).startOf("minute").format();
}
