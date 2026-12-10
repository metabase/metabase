import { t } from "ttag";

import type * as Lib from "metabase-lib";
import type { IconName } from "metabase-types/api";

export type SnippetItem = {
  name: string;
  description: string;
  /** Column references, like `[Text]`, become the blanks to fill in. */
  code: string;
};

export type ExpressionListGroup<T> = {
  name: string;
  icon: IconName;
  /** Groups of rows, with a line between them. */
  blocks: T[][];
};

/** The functions of a custom column, by section, in the order of the docs. */
export function getFunctionGroups(): ExpressionListGroup<Lib.DefinedClauseName>[] {
  return [
    {
      name: t`Logic`,
      icon: "function",
      blocks: [
        [
          "between",
          "case",
          "coalesce",
          "is-empty",
          "is-null",
          "in",
          "not-empty",
          "not-in",
          "not-null",
        ],
      ],
    },
    {
      name: t`Text`,
      icon: "string",
      blocks: [
        [
          "collate",
          "concat",
          "length",
          "lower",
          "ltrim",
          "replace",
          "rtrim",
          "trim",
          "upper",
        ],
        [
          "domain",
          "host",
          "path",
          "regex-match-first",
          "subdomain",
          "substring",
          "split-part",
        ],
        ["contains", "does-not-contain", "ends-with", "starts-with"],
      ],
    },
    {
      name: t`Dates`,
      icon: "calendar",
      blocks: [
        [
          "get-year",
          "get-month",
          "get-quarter",
          "get-week",
          "get-day",
          "get-day-of-week",
          "get-hour",
          "get-minute",
          "get-second",
        ],
        ["now", "today"],
        [
          "convert-timezone",
          "datetime-add",
          "datetime-diff",
          "datetime-subtract",
          "time-interval",
          "relative-time-interval",
          "relative-datetime",
          "interval",
        ],
      ],
    },
    {
      name: t`Numbers`,
      icon: "int",
      blocks: [
        ["abs", "exp", "log", "power", "sqrt"],
        ["ceil", "float", "floor", "integer", "round"],
      ],
    },
    {
      name: t`Conversion and format`,
      icon: "sync",
      blocks: [
        ["date", "datetime", "day-name", "month-name", "text", "quarter-name"],
      ],
    },
  ];
}

const TIME_FUNCTIONS: ReadonlySet<Lib.DefinedClauseName> = new Set([
  "get-hour",
  "get-minute",
  "get-second",
]);

export function getFunctionIcon(
  name: Lib.DefinedClauseName,
  groupIcon: IconName,
): IconName {
  return TIME_FUNCTIONS.has(name) ? "clock" : groupIcon;
}

/** Ready-made formulas for a custom column. */
export function getSnippetGroups(): ExpressionListGroup<SnippetItem>[] {
  return [
    {
      name: t`Text`,
      icon: "string",
      blocks: [
        [
          {
            name: t`Count characters`,
            description: t`The number of characters in the text, spaces included.`,
            code: `length([Text])`,
          },
        ],
        [
          {
            name: t`Replace text`,
            description: t`Replaces every match of one text with another, like removing "https://" from links.`,
            code: `replace([Text], "https://", "")`,
          },
          {
            name: t`Lowercase and trim spaces`,
            description: t`Makes the text lowercase and removes spaces at the start and end, so " Acme" and "acme" match.`,
            code: `lower(trim([Text]))`,
          },
        ],
        [
          {
            name: t`Domain of an email or website`,
            description: t`The domain with its ending, like "metabase.com" from "hello@metabase.com".`,
            code: `host([Text])`,
          },
          {
            name: t`Digits from text`,
            description: t`The first run of digits in the text, like "1042" from "Order #1042". The result is text.`,
            code: `regexExtract([Text], "[0-9]+")`,
          },
        ],
        [
          {
            name: t`Text contains a word`,
            description: t`True when the text contains the word, in any capitalization.`,
            code: `contains([Text], "refund", "case-insensitive")`,
          },
          {
            name: t`Text contains any of several words`,
            description: t`True when the text contains at least one of the words. Capitalization must match.`,
            code: `contains([Text], "student") OR contains([Text], "intern")`,
          },
        ],
        [
          {
            name: t`First characters of text`,
            description: t`The first 2 characters of the text, like "AB" from "AB-1234". Change 2 to take more.`,
            code: `substring([Text], 1, 2)`,
          },
          {
            name: t`Text before a separator`,
            description: t`Everything before the first separator, like "2026" from "2026-05-14".`,
            code: `splitPart([Text], "-", 1)`,
          },
          {
            name: t`Text after a separator`,
            description: t`The second part of the text split by a separator, like "invoices" from "docs/invoices". Change 2 for a later part.`,
            code: `splitPart([Text], "/", 2)`,
          },
        ],
      ],
    },
    {
      name: t`Dates`,
      icon: "calendar",
      blocks: [
        [
          {
            name: t`Age in years`,
            description: t`Whole years from the date until today, like an age from a birth date.`,
            code: `datetimeDiff([Date], today(), "year")`,
          },
          {
            name: t`Year of a date`,
            description: t`The year of the date as a number, like 2026.`,
            code: `year([Date])`,
          },
        ],
        [
          {
            name: t`Days since a date`,
            description: t`Days from the date until today. Dates in the future give negative numbers.`,
            code: `datetimeDiff([Date], today(), "day")`,
          },
          {
            name: t`Days between two dates`,
            description: t`Days from the first date to the second, like from order to delivery. Negative when the second date is earlier.`,
            code: `datetimeDiff([Date 1], [Date 2], "day")`,
          },
        ],
        [
          {
            name: t`Add days to a date`,
            description: t`The date plus a number of days, like a due date 7 days after an order. A negative number goes back.`,
            code: `datetimeAdd([Date], 7, "day")`,
          },
        ],
      ],
    },
    {
      name: t`Numbers`,
      icon: "int",
      blocks: [
        [
          {
            name: t`Multiply two columns`,
            description: t`One column times another, like price times quantity. Change * to +, - or / for other math.`,
            code: `[Number 1] * [Number 2]`,
          },
          {
            name: t`Higher of two columns`,
            description: t`The larger of the two values in each row.`,
            code: `case([Number 1] > [Number 2], [Number 1], [Number 2])`,
          },
          {
            name: t`Percent change between two columns`,
            description: t`How much the first value differs from the second, as a decimal: 0.25 is 25% more. Empty when the second is 0.`,
            code: `([Number 1] - [Number 2]) / [Number 2]`,
          },
        ],
        [
          {
            name: t`Make a number positive`,
            description: t`The number without its minus sign: -5 becomes 5.`,
            code: `abs([Number])`,
          },
          {
            name: t`Round to 2 decimals`,
            description: t`Rounds to 2 decimal places, like 3.14159 to 3.14.`,
            code: `round([Number] * 100) / 100`,
          },
          {
            name: t`Pad a number with a leading zero`,
            description: t`Turns 1 to 9 into "01" to "09", so that the numbers sort in order as text. The result is text.`,
            code: `case([Number] < 10, concat("0", text([Number])), text([Number]))`,
          },
        ],
        [
          {
            name: t`Group numbers into ranges`,
            description: t`Puts each number in a range: 30 or less, 31 to 60, and over 60. Edit the limits and the labels.`,
            code: `case([Number] <= 30, "30 or less", [Number] <= 60, "31–60", "Over 60")`,
          },
        ],
      ],
    },
    {
      name: t`Conversion and format`,
      icon: "sync",
      blocks: [
        [
          {
            name: t`Text to whole number`,
            description: t`Turns text like "42" into a number, to do math with it. Text with decimals, like "4.2", gives an error.`,
            code: `integer([Text])`,
          },
          {
            name: t`Text to date`,
            description: t`Turns text in the format "2026-05-14" into a date, to filter and group by it.`,
            code: `date([Text])`,
          },
          {
            name: t`Number or date to text`,
            description: t`Turns a number or a date into text, to join it with other text.`,
            code: `text([Column])`,
          },
          {
            name: t`Month name of a date`,
            description: t`The short name of the month, like "Oct".`,
            code: `monthName(month([Date]))`,
          },
        ],
      ],
    },
    {
      name: t`Rows and columns`,
      icon: "table",
      blocks: [
        [
          {
            name: t`Join text columns`,
            description: t`Joins two text columns with a separator, like a first and a last name. Empty when either is empty.`,
            code: `concat([Text 1], " ", [Text 2])`,
          },
        ],
        [
          {
            name: t`Replace empty values`,
            description: t`Uses a fallback, like 0, where the column is empty.`,
            code: `coalesce([Number], 0)`,
          },
          {
            name: t`Label empty and filled values`,
            description: t`One label where the column is empty, and another where it has a value.`,
            code: `case(isNull([Column]), "Not shipped", "Shipped")`,
          },
          {
            name: t`Add columns that may be empty`,
            description: t`Adds two columns, counting empty values as 0. A plain + is empty when either value is.`,
            code: `coalesce([Number 1], 0) + coalesce([Number 2], 0)`,
          },
          {
            name: t`Turn zeros into empty values`,
            description: t`Leaves the value empty where it's 0, so that averages skip it and divisions by it don't fail.`,
            code: `case([Number] != 0, [Number])`,
          },
        ],
        [
          {
            name: t`Label rows by a condition`,
            description: t`One label for rows that match a condition, and another for the rest.`,
            code: `case([Text] = "Done", "Closed", "Open")`,
          },
          {
            name: t`Flag rows with 1 or 0`,
            description: t`1 where the column has a value, and 0 where it's empty. Sum it to count the rows.`,
            code: `case(notNull([Column]), 1, 0)`,
          },
        ],
        [
          {
            name: t`Group values under labels`,
            description: t`Gives lists of values a label each, like states to regions. Other values get "Other".`,
            code: `case(in([Text], "CA", "OR", "WA"), "West", in([Text], "NY", "NJ"), "East", "Other")`,
          },
          {
            name: t`Value is one of a list`,
            description: t`True when the value is one of the listed values.`,
            code: `in([Text], "Paid", "Cleared")`,
          },
        ],
      ],
    },
  ];
}
