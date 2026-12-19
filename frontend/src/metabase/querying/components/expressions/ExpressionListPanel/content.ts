import { t } from "ttag";

import type * as Lib from "metabase-lib";
import type { IconName } from "metabase-types/api";

export type SnippetItem = {
  name: string;
  description: string;
  /** Column references in brackets, like `[Text]`, become the snippet fields. */
  code: string;
};

export type SnippetTabItem = SnippetItem | Lib.DefinedClauseName;

export type ExpressionListGroup<T> = {
  name: string;
  icon: IconName;
  blocks: T[][];
};

export function getFunctionGroups(): ExpressionListGroup<Lib.DefinedClauseName>[] {
  return [
    {
      name: t`Logic`,
      icon: "function",
      blocks: [
        [
          "between",
          "case",
          "if",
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

export function getSnippetTabLabel(expressionMode: Lib.ExpressionMode) {
  switch (expressionMode) {
    case "filter":
      return t`Conditions`;
    case "aggregation":
      return t`Aggregations`;
    default:
      return t`Snippets`;
  }
}

export function getSnippetTabGroups(
  expressionMode: Lib.ExpressionMode,
): ExpressionListGroup<SnippetTabItem>[] {
  switch (expressionMode) {
    case "filter":
      return getConditionGroups();
    case "aggregation":
      return getAggregationGroups();
    default:
      return getSnippetGroups();
  }
}

function getSnippetGroups(): ExpressionListGroup<SnippetItem>[] {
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
            description: t`Joins two text columns with a separator, like a first and a last name.`,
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
            description: t`Leaves the value empty where it's 0, so that averages skip it.`,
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

function getConditionGroups(): ExpressionListGroup<SnippetItem>[] {
  return [
    {
      name: t`Text`,
      icon: "string",
      blocks: [
        [
          {
            name: t`Text longer than N characters`,
            description: t`Rows where the text has more than 100 characters.`,
            code: `length([Text]) > 100`,
          },
          {
            name: t`Text contains a word`,
            description: t`Rows where the text contains the word, in any capitalization.`,
            code: `contains([Text], "refund", "case-insensitive")`,
          },
          {
            name: t`Text contains any of several words`,
            description: t`Rows where the text contains at least one of the words. Capitalization must match.`,
            code: `contains([Text], "student") OR contains([Text], "intern")`,
          },
          {
            name: t`Text starts with`,
            description: t`Rows where the text starts with the given text, like "AB" in "AB-1234". Capitalization must match.`,
            code: `startsWith([Text], "AB")`,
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
            name: t`Dates this month`,
            description: t`Rows with a date in the current calendar month.`,
            code: `interval([Date], 0, "month")`,
          },
          {
            name: t`Dates in the last N days`,
            description: t`Rows with a date in the 30 days before today, not counting today. Change -30 for another range.`,
            code: `interval([Date], -30, "day")`,
          },
          {
            name: t`Dates in the next N days`,
            description: t`Rows with a date in the 7 days after today, not counting today.`,
            code: `interval([Date], 7, "day")`,
          },
          {
            name: t`Dates in a given year`,
            description: t`Rows with a date in 2026.`,
            code: `year([Date]) = 2026`,
          },
          {
            name: t`Dates before a given date`,
            description: t`Rows with a date before January 1, 2026. Use > for dates after it.`,
            code: `[Date] < "2026-01-01"`,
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
            name: t`Rows where a column has a value`,
            description: t`Rows where the column has a value. Empty text counts as a value.`,
            code: `notNull([Column])`,
          },
          {
            name: t`One date after another`,
            description: t`Rows where the first date is later than the second, like orders shipped after their due date.`,
            code: `[Date 1] > [Date 2]`,
          },
          {
            name: t`Value is one of a list`,
            description: t`Rows where the value is one of the listed values.`,
            code: `in([Text], "Paid", "Cleared")`,
          },
        ],
      ],
    },
  ];
}

function getAggregationGroups(): ExpressionListGroup<SnippetTabItem>[] {
  return [
    {
      name: t`Rows and columns`,
      icon: "table",
      blocks: [
        [
          {
            name: t`Count rows`,
            description: t`The number of rows.`,
            code: `Count()`,
          },
          {
            name: t`Count rows that match`,
            description: t`The number of rows that match a condition.`,
            code: `CountIf([Text] = "Done")`,
          },
          {
            name: t`Count unique values`,
            description: t`The number of different values in a column.`,
            code: `Distinct([Column])`,
          },
        ],
        [
          {
            name: t`Total of a column`,
            description: t`Adds up all the values of a column.`,
            code: `Sum([Number])`,
          },
          {
            name: t`Difference between two totals`,
            description: t`The total of one column minus the total of another.`,
            code: `Sum([Number 1]) - Sum([Number 2])`,
          },
        ],
        [
          {
            name: t`Total for matching rows`,
            description: t`Adds up a column only for the rows that match a condition.`,
            code: `SumIf([Number], [Text] = "Paid")`,
          },
          {
            name: t`Unique values in matching rows`,
            description: t`The number of different values among the rows that match a condition.`,
            code: `DistinctIf([Column], [Text] = "Done")`,
          },
          {
            name: t`Average for matching rows`,
            description: t`The average of a column only for the rows that match a condition.`,
            code: `Average(case([Text] = "Done", [Number]))`,
          },
          {
            name: t`Percentage of rows that match`,
            description: t`The share of rows that match a condition, as a decimal: 0.25 is 25%.`,
            code: `Share([Text] = "Done")`,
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
            name: t`Average days between two dates`,
            description: t`The average number of days from one date to another, like from order to delivery.`,
            code: `Average(datetimeDiff([Date 1], [Date 2], "day"))`,
          },
          {
            name: t`Count rows from the last N days`,
            description: t`The number of rows with a date in the 30 days before today, not counting today.`,
            code: `CountIf(interval([Date], -30, "day"))`,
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
            name: t`Running total`,
            description: t`The total so far, row by row. Group by a date to see it grow over time.`,
            code: `CumulativeSum([Number])`,
          },
        ],
        [
          {
            name: t`Previous period's total`,
            description: t`The total of the row before, like last month's sales next to this month's. Group by a date first.`,
            code: `Offset(Sum([Number]), -1)`,
          },
          {
            name: t`Percent change from the previous period`,
            description: t`How much the total changed from the row before, as a decimal: 0.1 is 10% more. Group by a date first.`,
            code: `(Sum([Number]) - Offset(Sum([Number]), -1)) / Offset(Sum([Number]), -1)`,
          },
          {
            name: t`Rate of one outcome out of two`,
            description: t`Yes divided by yes plus no, like a conversion rate. Rows with other values don't count.`,
            code: `CountIf([Text] = "Yes") / (CountIf([Text] = "Yes") + CountIf([Text] = "No"))`,
          },
        ],
        [
          "avg",
          "count",
          "count-where",
          "cum-count",
          "cum-sum",
          "distinct",
          "distinct-where",
          "max",
          "median",
          "min",
          "offset",
          "percentile",
          "share",
          "stddev",
          "sum",
          "sum-where",
          "var",
        ],
      ],
    },
  ];
}
