import { t } from "ttag";

import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getClauseDefinition } from "./clause";

export type FunctionSummaryOptions = {
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;
};

/** The first sentence of a function's description, as plain text. */
export function getFunctionSummary(
  name: Lib.DefinedClauseName,
  { database, reportTimezone }: FunctionSummaryOptions,
) {
  const description = getClauseDefinition(name).description?.(
    database ?? {},
    reportTimezone,
  );
  if (isEmpty(description)) {
    return undefined;
  }
  return getFirstSentence(description).replace(/[`$]/g, "").trim();
}

/** The text up to the first period that ends a sentence, outside parentheses like "(eg. a)". */
function getFirstSentence(text: string) {
  let depth = 0;
  for (let index = 0; index < text.length; index++) {
    const char = text[index];
    const isSentenceEnd =
      char === "." &&
      depth === 0 &&
      /^\s|^$/.test(text.slice(index + 1, index + 2));
    if (isSentenceEnd) {
      return text.slice(0, index + 1);
    }
    if (char === "(") {
      depth++;
    } else if (char === ")") {
      depth = Math.max(0, depth - 1);
    }
  }
  return text;
}

/** The short copy written for the function, or else the first sentence of its description. */
export function getShortSummary(
  name: Lib.DefinedClauseName,
  options: FunctionSummaryOptions,
) {
  return getShortSummaries()[name] ?? getFunctionSummary(name, options);
}

function getShortSummaries(): Partial<Record<Lib.DefinedClauseName, string>> {
  return {
    between: t`Checks whether a date or number falls within a range, including both ends.`,
    case: t`Checks conditions in order and gives the result for the first one that's true.`,
    if: t`Checks conditions in order and gives the result for the first one that's true. Same as case.`,
    coalesce: t`Gives the first value that isn't missing, checking from left to right.`,
    "is-empty": t`Checks whether text is blank or missing.`,
    "is-null": t`Checks whether a value is missing.`,
    in: t`Checks whether a value matches any of the values you list.`,
    "not-empty": t`Checks that text isn't blank or missing.`,
    "not-in": t`Checks that a value matches none of the values you list.`,
    "not-null": t`Checks that a value isn't missing.`,
    collate: t`Sets the language rules used to sort and compare text.`,
    concat: t`Joins two or more pieces of text together.`,
    length: t`Counts the characters in a text.`,
    lower: t`Changes text to lower case.`,
    ltrim: t`Removes spaces from the start of a text.`,
    replace: t`Replaces text with other text, everywhere it appears.`,
    rtrim: t`Removes spaces from the end of a text.`,
    trim: t`Removes spaces from the start and end of a text.`,
    upper: t`Changes text to upper case.`,
    domain: t`Gets the domain name from a URL or email.`,
    host: t`Gets the domain name and its ending from a URL or email.`,
    path: t`Gets the page path from a URL.`,
    "regex-match-first": t`Gets the first part of a text that matches a pattern, written as a regular expression.`,
    subdomain: t`Gets the subdomain from a URL.`,
    substring: t`Gets part of a text, starting at the position you choose.`,
    "split-part": t`Splits text wherever a separator appears and gives you one of the pieces.`,
    contains: t`Checks whether text includes any of the words you're looking for.`,
    "does-not-contain": t`Checks that text includes none of the words you're looking for.`,
    "ends-with": t`Checks whether text ends with any of the words you're looking for.`,
    "starts-with": t`Checks whether text starts with any of the words you're looking for.`,
    "get-year": t`Gets the year from a date.`,
    "get-month": t`Gets the month from a date, as a number.`,
    "get-quarter": t`Gets the quarter from a date, as a number.`,
    "get-week": t`Gets the week of the year from a date, as a number.`,
    "get-day": t`Gets the day of the month from a date, as a number.`,
    "get-day-of-week": t`Gets the day of the week from a date, as a number.`,
    "get-hour": t`Gets the hour from a date and time, as a number.`,
    "get-minute": t`Gets the minutes from a date and time, as a number.`,
    "get-second": t`Gets the seconds from a date and time, as a number.`,
    now: t`Gets the current date and time.`,
    today: t`Gets today's date.`,
    "convert-timezone": t`Changes a date and time to another time zone.`,
    "datetime-add": t`Adds an amount of time to a date.`,
    "datetime-diff": t`Counts the time from one date to another, in the unit you choose.`,
    "datetime-subtract": t`Subtracts an amount of time from a date.`,
    "time-interval": t`Checks whether a date falls in a period relative to now.`,
    "relative-time-interval": t`Checks whether a date falls in a period that begins at a distance from now.`,
    "relative-datetime": t`Gets a point in time counted from now, such as 30 days ago. Rounds down to the unit you choose.`,
    interval: t`Creates a length of time, such as 7 days, to add to or subtract from a date.`,
    abs: t`Removes the minus sign from a number, so it's always positive.`,
    exp: t`Raises e (about 2.718) to the power of a number.`,
    log: t`Gets the base 10 logarithm of a number.`,
    power: t`Raises a number to a power.`,
    sqrt: t`Gets the square root of a number.`,
    ceil: t`Rounds a number up to a whole number.`,
    float: t`Turns text into a decimal number.`,
    floor: t`Rounds a number down to a whole number.`,
    integer: t`Turns text or a decimal number into a whole number. Decimal numbers are rounded.`,
    round: t`Rounds a number to the nearest whole number.`,
    date: t`Turns text, or a date and time, into a date without the time.`,
    datetime: t`Turns text, a number or bytes into a date and time.`,
    "day-name": t`Gets the name of a weekday from its number.`,
    "month-name": t`Gets the short name of a month from its number, such as "Oct".`,
    text: t`Turns a number or a date into text.`,
    "quarter-name": t`Gets the name of a quarter from its number, such as "Q1".`,
  };
}
