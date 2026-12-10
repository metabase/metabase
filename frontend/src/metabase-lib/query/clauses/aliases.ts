import type { DefinedClauseName } from "./clauses";

/**
 * Other names of the functions, from SQL, spreadsheets and plain words, so that a search for
 * `ifnull` finds `coalesce`. They are lower case and stay untranslated, like the function names.
 */
export const CLAUSE_ALIASES: Partial<
  Record<DefinedClauseName, readonly string[]>
> = {
  // Text
  text: ["string", "tostring", "tochar", "cast"],
  lower: ["lowercase", "lcase", "tolower"],
  upper: ["uppercase", "ucase", "toupper", "capitalize"],
  substring: ["substr", "mid", "slice", "left"],
  "split-part": ["split", "split_part"],
  "regex-match-first": ["regex", "regexp", "regexp_substr", "regexextract"],
  concat: ["join", "combine", "append", "concatenate"],
  replace: ["substitute", "translate"],
  length: ["len", "char_length", "character_length"],
  trim: ["strip", "btrim"],
  rtrim: ["rstrip", "trim end"],
  ltrim: ["lstrip", "trim start"],
  domain: ["email domain", "url domain"],
  host: ["hostname"],
  contains: ["find", "search", "includes", "like", "instr"],
  "does-not-contain": ["not like", "excludes"],
  "starts-with": ["begins with", "prefix"],
  "ends-with": ["suffix"],
  "is-empty": ["blank", "isblank"],
  "not-empty": ["not blank", "has value"],

  // Date and time
  "day-name": ["weekday name"],
  "relative-datetime": ["ago", "from now"],
  "get-year": ["extract year", "datepart"],
  "get-week": ["weeknum", "week number", "isoweek"],
  "get-day": ["day of month"],
  "get-day-of-week": ["dayofweek", "dow"],
  "datetime-diff": ["datediff", "date diff", "timestampdiff", "age"],
  "datetime-add": ["dateadd", "date add", "edate", "timestampadd"],
  "datetime-subtract": ["datesub", "date sub", "date_sub"],
  now: ["current_timestamp", "getdate", "sysdate"],
  today: ["current_date", "curdate"],
  "convert-timezone": ["timezone", "at time zone", "convert_tz"],
  date: ["todate", "datevalue", "to_date"],
  datetime: ["todatetime", "timestamp", "to_timestamp"],

  // Numbers
  integer: ["int", "toint", "parseint"],
  float: ["decimal", "double", "tofloat", "numeric"],
  abs: ["absolute"],
  floor: ["round down", "rounddown", "trunc", "truncate"],
  ceil: ["ceiling", "round up", "roundup"],
  round: ["nearest", "mround"],
  sqrt: ["square root"],
  power: ["pow", "exponent"],
  log: ["log10", "logarithm"],
  exp: ["exponential"],

  // Logic
  "is-null": ["isna", "missing"],
  "not-null": ["isnotnull", "notna"],
  coalesce: ["ifnull", "nvl", "iferror", "fallback", "default"],
  case: ["switch", "when", "ifs", "decode"],
  if: ["iif", "ternary"],
  in: ["isin", "one of"],
  "not-in": ["none of"],

  // Aggregations
  count: ["rows", "counta"],
  sum: ["total"],
  distinct: ["unique", "count distinct", "countunique", "nunique"],
  stddev: ["stdev", "std", "standard deviation"],
  avg: ["average", "mean"],
  median: ["p50"],
  min: ["minimum", "smallest"],
  max: ["maximum", "largest"],
  share: ["ratio", "percent", "proportion"],
  "count-where": ["countif", "countifs"],
  "distinct-where": ["distinctif"],
  "sum-where": ["sumif", "sumifs"],
  var: ["variance", "var_pop"],
  percentile: ["quantile", "percentile_cont"],
  "cum-count": ["running count", "cumulative count"],
  "cum-sum": ["running total", "cumsum", "cumulative total"],
  offset: ["lag", "lead", "previous"],
};
