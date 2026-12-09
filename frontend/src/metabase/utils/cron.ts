import cronstrue from "cronstrue";
import { t } from "ttag";

import MetabaseSettings from "metabase/utils/settings";
import { has24HourModeSetting } from "metabase/utils/time-dayjs";

// Ported from cron-expression-validator 1.0.20 by Anusha Ihalapathirana, ISC License.

interface FieldResult {
  isValid: boolean;
  errors: string[];
}

interface NamedField {
  min: number;
  max: number;
  names: readonly string[];
  getRangeError: () => string;
  getNameError: () => string;
  getStepError: (step: string) => string;
}

const MAX_SECOND_OR_MINUTE = 59;
const MAX_HOUR = 23;
const MIN_DAY_OF_MONTH = 1;
const MAX_DAY_OF_MONTH = 31;
const MAX_LAST_DAY_OFFSET = 30;
const MAX_NTH_DAY_OF_WEEK = 5;
const MIN_YEAR = 1970;
const MAX_YEAR = 2099;
const MAX_YEAR_STEP = 129;

const getInvalidExpressionError = () => t`Invalid cron expression`;
const getTimeError = () =>
  t`Minute and second values must be between 0 and 59 and hour values must be between 0 and 23`;
const getDayOfMonthError = () =>
  t`Day of month values must be between 1 and 31`;
const getNoSpecificValueError = () =>
  t`You must use ? in the day-of-week or day-of-month field`;

const MONTH: NamedField = {
  min: 1,
  max: 12,
  names: [
    "jan",
    "feb",
    "mar",
    "apr",
    "may",
    "jun",
    "jul",
    "aug",
    "sep",
    "oct",
    "nov",
    "dec",
  ],
  getRangeError: () => t`Month values must be between 1 and 12`,
  getNameError: () =>
    t`Month values must be JAN, FEB, MAR, APR, MAY, JUN, JUL, AUG, SEP, OCT, NOV, DEC or between 1 and 12`,
  getStepError: (step) =>
    t`(Month) - Expression ${step} is not a valid increment value. Accepted values are 0-12`,
};

const DAY_OF_WEEK: NamedField = {
  min: 1,
  max: 7,
  names: ["sun", "mon", "tue", "wed", "thu", "fri", "sat"],
  getRangeError: () => t`Day-of-week values must be between 1 and 7`,
  getNameError: () =>
    t`Day-of-week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L #`,
  getStepError: (step) =>
    t`Expression ${step} is not a valid increment value. Accepted values are 0-7`,
};

function toResult(
  isValid: boolean,
  errors: (string | false)[] = [],
): FieldResult {
  return {
    isValid,
    errors: errors.filter((error) => error !== false),
  };
}

function isNumeric(value: string) {
  return !Number.isNaN(parseInt(value));
}

function isInRange(values: string[], min: number, max: number) {
  return values.every(
    (value) => parseInt(value) >= min && parseInt(value) <= max,
  );
}

function isName(values: string[], names: readonly string[]) {
  return values.every((value) => names.includes(value.toLowerCase()));
}

function isTimeInRange(values: string[], max: number) {
  return values.every((value) => Number(value) >= 0 && Number(value) <= max);
}

function validateTime(value: string, max: number) {
  if (value === "*") {
    return toResult(true);
  }
  if (value.includes("/")) {
    const parts = value.split("/");
    const [start, step] = parts;
    return toResult(
      isTimeInRange(parts, max) ||
        (start === "*" && isTimeInRange([step], max)),
    );
  }
  if (value.includes("-") || value.includes(",")) {
    const isValid = isTimeInRange(value.split(/[-,]/), max);
    return toResult(isValid, [!isValid && getTimeError()]);
  }
  const isValid = isInRange([value], 0, max);
  return toResult(isValid, [!isValid && getTimeError()]);
}

function validateDayOfMonth(dayOfMonth: string, dayOfWeek: string) {
  if (
    (dayOfMonth === "*" && dayOfWeek !== "*") ||
    (dayOfMonth === "?" && dayOfWeek !== "?")
  ) {
    return toResult(true);
  }
  if (dayOfWeek === "?") {
    if (dayOfMonth.includes("/")) {
      const [start, step] = dayOfMonth.split("/");
      const isValidStart =
        start === "*" || isInRange([start], MIN_DAY_OF_MONTH, MAX_DAY_OF_MONTH);
      const isValidStep = isInRange([step], 0, MAX_DAY_OF_MONTH);
      return toResult(isValidStart && isValidStep, [
        getDayOfMonthError(),
        !isValidStep &&
          t`(Day of month) - Expression ${step} is not a valid increment value. Accepted values are 0-31`,
      ]);
    }
    if (dayOfMonth.includes("-")) {
      const parts = dayOfMonth.split("-");
      const [start, offset] = parts;
      const isLastDayOffset =
        start === "L" && isInRange([offset], 1, MAX_LAST_DAY_OFFSET);
      const isValidRange = isInRange(parts, MIN_DAY_OF_MONTH, MAX_DAY_OF_MONTH);
      return toResult(isValidRange || isLastDayOffset, [
        !isLastDayOffset && t`Offset from last day must be less or equal 30`,
        !isValidRange && start !== "L" && getDayOfMonthError(),
      ]);
    }
    if (dayOfMonth.includes(",")) {
      const isValid = isInRange(
        dayOfMonth.split(","),
        MIN_DAY_OF_MONTH,
        MAX_DAY_OF_MONTH,
      );
      return toResult(isValid, [!isValid && getDayOfMonthError()]);
    }
    const lowerCaseDayOfMonth = dayOfMonth.toLowerCase();
    if (lowerCaseDayOfMonth === "l" || lowerCaseDayOfMonth === "lw") {
      return toResult(true);
    }
    if (dayOfMonth !== "?" && !lowerCaseDayOfMonth.includes("l")) {
      return toResult(
        isInRange([dayOfMonth], MIN_DAY_OF_MONTH, MAX_DAY_OF_MONTH),
      );
    }
  }
  const isSameWildcard =
    dayOfMonth === dayOfWeek && (dayOfMonth === "*" || dayOfMonth === "?");
  return toResult(false, [
    isSameWildcard ? getNoSpecificValueError() : getDayOfMonthError(),
  ]);
}

function validateNamedField(value: string, field: NamedField) {
  if (value.includes("/")) {
    const [start, step] = value.split("/");
    const isValidStart = isInRange([start], field.min, field.max);
    const isValidStep = isInRange([step], 0, field.max);
    return toResult(isValidStart && isValidStep, [
      !isValidStart && field.getRangeError(),
      !isValidStep && field.getStepError(step),
    ]);
  }
  if (value.includes("-")) {
    const parts = value.split("-");
    const [start, end] = parts;
    const isNumericRange = isNumeric(start) && isNumeric(end);
    const isNameRange = !isNumeric(start) && !isNumeric(end);
    const isValidNumbers = isInRange(parts, field.min, field.max);
    const isValidNames = isName(parts, field.names);
    return toResult(isNumericRange ? isValidNumbers : isValidNames, [
      isNumericRange && !isValidNumbers && field.getRangeError(),
      isNameRange && !isValidNames && field.getNameError(),
    ]);
  }
  const parts = value.split(",");
  const isNumericList = isNumeric(parts[0]);
  const isValid = isNumericList
    ? isInRange(parts, field.min, field.max)
    : isName(parts, field.names);
  const error = isNumericList ? field.getRangeError() : field.getNameError();
  return toResult(isValid, [!isValid && error]);
}

function validateMonth(month: string) {
  if (month === "*") {
    return toResult(true);
  }
  return validateNamedField(month, MONTH);
}

function validateDayOfWeek(dayOfWeek: string, dayOfMonth: string) {
  if (
    (dayOfWeek === "*" && dayOfMonth !== "*") ||
    (dayOfWeek === "?" && dayOfMonth !== "?") ||
    dayOfWeek.toLowerCase() === "l"
  ) {
    return toResult(true);
  }
  if (dayOfWeek === "*") {
    return toResult(false);
  }
  if (dayOfMonth !== "?") {
    return toResult(false, [
      t`Day-of-Week values must be SUN, MON, TUE, WED, THU, FRI, SAT OR between 1 and 7, - * ? / L # or * or /`,
    ]);
  }
  const isNthDayOfWeek = dayOfWeek.includes("#") && !/[/,-]/.test(dayOfWeek);
  if (isNthDayOfWeek) {
    const [day, nth] = dayOfWeek.split("#");
    const isValidDay = isInRange([day], DAY_OF_WEEK.min, DAY_OF_WEEK.max);
    const isValidNth = isInRange([nth], 1, MAX_NTH_DAY_OF_WEEK);
    return toResult(isValidDay && isValidNth, [
      !isValidDay &&
        t`Unsupported day of week value. Possible values are 1-7 or SUN-SAT , - * ? / L #`,
      !isValidNth &&
        t`A numeric value between 1 and 5 must follow the # option`,
    ]);
  }
  return validateNamedField(dayOfWeek, DAY_OF_WEEK);
}

function isYear(values: string[]) {
  return isInRange(values, MIN_YEAR, MAX_YEAR);
}

function validateYear(year: string) {
  if (year === "*") {
    return toResult(true);
  }
  if (year.includes("/")) {
    const [start, step] = year.split("/");
    const isValidStart = isYear([start]);
    const isValidStep = isInRange([step], 0, MAX_YEAR_STEP);
    return toResult(isValidStart && isValidStep, [
      !isValidStart &&
        t`(Year) - Unsupported value ${start} for field. Possible values are 1970-2099 , - * /`,
      !isValidStep &&
        t`(Year) - Expression ${step} is not a valid increment value. Accepted values are 0-129`,
    ]);
  }
  if (year.includes("-")) {
    const parts = year.split("-");
    const [start, end] = parts;
    const isValidRange = parseInt(start) <= parseInt(end);
    return toResult(isYear(parts) && isValidRange, [
      !isValidRange && t`Start year must be less than stop year`,
    ]);
  }
  const isValid = isYear(year.split(","));
  return toResult(isValid, [
    !isValid &&
      t`Unsupported year value. Possible values are 1970-2099 , - * /`,
  ]);
}

// Validates a cron expression that starts with seconds and may end with a year.
export function validateCronExpression(
  cronExpression: string,
): string | undefined {
  const fields = cronExpression.split(" ");
  if (fields.length !== 6 && fields.length !== 7) {
    return getInvalidExpressionError();
  }

  const [seconds, minutes, hours, dayOfMonth, month, dayOfWeek, year = ""] =
    fields.map((field) => field.trim());
  const results = [
    validateTime(seconds, MAX_SECOND_OR_MINUTE),
    validateTime(minutes, MAX_SECOND_OR_MINUTE),
    validateTime(hours, MAX_HOUR),
    validateDayOfMonth(dayOfMonth, dayOfWeek),
    validateMonth(month),
    validateDayOfWeek(dayOfWeek, dayOfMonth),
    ...(year !== "" ? [validateYear(year)] : []),
  ];
  if (results.every((result) => result.isValid)) {
    return;
  }
  const errors = results.flatMap((result) => result.errors);
  return errors.at(-1) ?? getInvalidExpressionError();
}

export function explainCronExpression(cronExpression: string) {
  return cronstrue.toString(cronExpression, {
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
