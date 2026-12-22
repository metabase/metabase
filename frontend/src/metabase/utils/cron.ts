import cronstrue from "cronstrue";
import { t } from "ttag";

import MetabaseSettings from "metabase/utils/settings";
import { has24HourModeSetting } from "metabase/utils/time-dayjs";

interface CronField {
  min: number;
  max: number;
  names: readonly string[];
  getRangeError: () => string;
  getSyntaxError: () => string;
}

const MAX_LAST_DAY_OFFSET = 30;
const MAX_NTH_DAY_OF_WEEK = 5;

const getTimeError = () =>
  t`Minute and second values must be between 0 and 59 and hour values must be between 0 and 23`;
const getDayOfMonthError = () =>
  t`Day of month values must be between 1 and 31`;
const getNoSpecificValueError = () =>
  t`You must use ? in the day-of-week or day-of-month field`;
const getInvalidExpressionError = () => t`Invalid cron expression`;

const MINUTES: CronField = {
  min: 0,
  max: 59,
  names: [],
  getRangeError: getTimeError,
  getSyntaxError: getTimeError,
};

const HOURS: CronField = {
  min: 0,
  max: 23,
  names: [],
  getRangeError: getTimeError,
  getSyntaxError: getTimeError,
};

const DAYS_OF_MONTH: CronField = {
  min: 1,
  max: 31,
  names: [],
  getRangeError: getDayOfMonthError,
  getSyntaxError: getDayOfMonthError,
};

const MONTHS: CronField = {
  min: 1,
  max: 12,
  names: [
    "JAN",
    "FEB",
    "MAR",
    "APR",
    "MAY",
    "JUN",
    "JUL",
    "AUG",
    "SEP",
    "OCT",
    "NOV",
    "DEC",
  ],
  getRangeError: () => t`Month values must be between 1 and 12`,
  getSyntaxError: () =>
    t`Month values must be JAN, FEB, MAR, APR, MAY, JUN, JUL, AUG, SEP, OCT, NOV, DEC or between 1 and 12`,
};

const DAYS_OF_WEEK: CronField = {
  min: 1,
  max: 7,
  names: ["SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"],
  getRangeError: () => t`Day-of-week values must be between 1 and 7`,
  getSyntaxError: () =>
    t`Day-of-week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L #`,
};

function isNumber(value: string) {
  return /^\d+$/.test(value);
}

function validateNumber(value: string, field: CronField) {
  if (!isNumber(value)) {
    return field.getSyntaxError();
  }
  const number = Number(value);
  if (number < field.min || number > field.max) {
    return field.getRangeError();
  }
}

function validateRangeItem(item: string, field: CronField) {
  if (item === "?") {
    return getNoSpecificValueError();
  }

  const [range, step, ...extraSteps] = item.split("/");
  if (extraSteps.length > 0) {
    return field.getSyntaxError();
  }
  if (step !== undefined) {
    if (!isNumber(step)) {
      return field.getSyntaxError();
    }
    if (Number(step) === 0) {
      return getInvalidExpressionError();
    }
    if (Number(step) > field.max) {
      return field.getRangeError();
    }
  }

  // Quartz reads an empty start, as in "/5", as "*".
  if (range === "*" || range === "") {
    return;
  }

  const [start, end, ...extraEnds] = range.split("-");
  if (extraEnds.length > 0) {
    return field.getSyntaxError();
  }

  const isNameRange =
    field.names.includes(start) &&
    (end === undefined || field.names.includes(end));
  if (isNameRange) {
    // Quartz ignores a step after a name, as in "MON-FRI/2", so a name with a step is an error.
    return step === undefined ? undefined : field.getSyntaxError();
  }

  return (
    validateNumber(start, field) ??
    (end === undefined ? undefined : validateNumber(end, field))
  );
}

function validateDayOfMonthItem(item: string) {
  if (item === "L" || item === "LW") {
    return;
  }

  const lastDayOffset = /^L-(\d+)W?$/.exec(item)?.[1];
  if (lastDayOffset !== undefined) {
    return Number(lastDayOffset) <= MAX_LAST_DAY_OFFSET
      ? undefined
      : t`Offset from last day must be less or equal 30`;
  }

  const nearestWeekday = /^(\d+)W$/.exec(item)?.[1];
  if (nearestWeekday !== undefined) {
    return validateNumber(nearestWeekday, DAYS_OF_MONTH);
  }

  return validateRangeItem(item, DAYS_OF_MONTH);
}

function validateDayOfWeek(day: string) {
  return DAYS_OF_WEEK.names.includes(day)
    ? undefined
    : validateNumber(day, DAYS_OF_WEEK);
}

function validateDayOfWeekItem(item: string) {
  if (item === "L") {
    return;
  }

  const lastDayOfWeek = /^(.+)L$/.exec(item)?.[1];
  if (lastDayOfWeek !== undefined) {
    return validateDayOfWeek(lastDayOfWeek);
  }

  const nthDayOfWeek = /^(.+)#(.*)$/.exec(item);
  if (nthDayOfWeek !== null) {
    const [, day, nth] = nthDayOfWeek;
    const isValidNth =
      isNumber(nth) && Number(nth) >= 1 && Number(nth) <= MAX_NTH_DAY_OF_WEEK;
    return (
      validateDayOfWeek(day) ??
      (isValidNth
        ? undefined
        : t`A numeric value between 1 and 5 must follow the # option`)
    );
  }

  return validateRangeItem(item, DAYS_OF_WEEK);
}

function validateField(
  value: string,
  field: CronField,
  validateItem: (item: string) => string | undefined,
) {
  const items = value.split(",").filter((item) => item !== "");
  if (items.length === 0) {
    return field.getSyntaxError();
  }
  return items.map(validateItem).find((error) => error !== undefined);
}

function validateDayOfMonthField(value: string) {
  if (value === "?") {
    return;
  }
  // Quartz rejects L in a list of days, keeps only the lowest day of a list with W,
  // and ignores the days in a list with ?.
  if (value.includes(",") && /[?LW]/.test(value)) {
    return getInvalidExpressionError();
  }
  return validateField(value, DAYS_OF_MONTH, validateDayOfMonthItem);
}

function validateDayOfWeekField(value: string) {
  if (value === "?") {
    return;
  }
  // Quartz rejects L in a list of days, keeps only the lowest day of a list with #,
  // and ignores the days in a list with ?.
  if (value.includes(",") && /[?L#]/.test(value)) {
    return getInvalidExpressionError();
  }
  return validateField(value, DAYS_OF_WEEK, validateDayOfWeekItem);
}

export function normalizeCronSpacing(cronExpression: string): string {
  return cronExpression.trim().split(/\s+/).join(" ");
}

// Validates minutes, hours, day of month, month and day of week against Quartz's cron syntax.
export function validateCronExpression(
  cronExpression: string,
): string | undefined {
  const fields = normalizeCronSpacing(cronExpression).toUpperCase().split(" ");
  if (fields.length === 6 || fields.length === 7) {
    return t`Seconds and year properties are not allowed`;
  }
  if (fields.length !== 5) {
    return getInvalidExpressionError();
  }

  const [minutes, hours, daysOfMonth, months, daysOfWeek] = fields;
  const fieldError =
    validateField(minutes, MINUTES, (item) =>
      validateRangeItem(item, MINUTES),
    ) ??
    validateField(hours, HOURS, (item) => validateRangeItem(item, HOURS)) ??
    validateDayOfMonthField(daysOfMonth) ??
    validateField(months, MONTHS, (item) => validateRangeItem(item, MONTHS)) ??
    validateDayOfWeekField(daysOfWeek);
  if (fieldError !== undefined) {
    return fieldError;
  }

  const hasDaysOfMonth = daysOfMonth !== "?";
  const hasDaysOfWeek = daysOfWeek !== "?";
  if (hasDaysOfMonth === hasDaysOfWeek) {
    return getNoSpecificValueError();
  }
}

export function explainCronExpression(cronExpression: string) {
  return cronstrue.toString(normalizeCronSpacing(cronExpression), {
    verbose: false,
    locale: MetabaseSettings.get("site-locale"),
    use24HourTimeFormat: has24HourModeSetting(),
    dayOfWeekStartIndexZero: false,
  });
}

function lowerCaseFirstLetter(str: string) {
  return str.charAt(0).toLowerCase() + str.slice(1);
}

export function getScheduleExplanation(cronExpression: string): string | null {
  try {
    return lowerCaseFirstLetter(explainCronExpression(cronExpression));
  } catch {
    return null;
  }
}

// Remove seconds and years
export function formatCronExpressionForUI(cronExpression: string): string {
  const [, ...partsWithoutSeconds] = cronExpression.split(" ");
  const partsWithoutSecondsAndYear = partsWithoutSeconds.slice(0, -1);
  return partsWithoutSecondsAndYear.join(" ");
}
