type SqlFix = {
  from: number;
  to: number;
  replacement: string;
};

type SqlRule = {
  pattern: RegExp;
  /**
   * Returns the replacement for the matched text, or null when the match has no safe
   * conversion. `maskedGroups` have the same positions, with texts and column names masked.
   */
  convert: (groups: string[], maskedGroups: string[]) => string | null;
};

const SQL_SIGNALS = [
  /\bSELECT\b/i,
  /\bFROM\b/i,
  /\bWHERE\b/i,
  /\bGROUP\s+BY\b/i,
  /\bORDER\s+BY\b/i,
  /\bCASE\s+WHEN\b/i,
  /\bTHEN\b/i,
  /\bEND\b\s*$/i,
  /\bIS\s+(NOT\s+)?NULL\b/i,
  /\bI?LIKE\b/i,
  /\bCAST\s*\(/i,
  /\bCOUNT\s*\(\s*\*\s*\)/i,
  /\bCURRENT_(DATE|TIMESTAMP)\b/i,
  /\bINTERVAL\s+'/i,
  // not `AND in(…)`, which is the in() function
  /(?:[\])'"]|\b(?!(?:and|or|not)\b)[\w.]+)\s+(NOT\s+)?IN\s*\(/i,
  /\bBETWEEN\b[^,()]*\bAND\b/i,
  /<>/,
  /\|\|/,
  /::/,
];

// a column, a word, a call without nested parentheses, a text or a number; see `maskLiterals`
const OPERAND = String.raw`(?:\[x*\]|"x*"|'x*'|[A-Za-z_][\w.]*(?:\s*\([^()]*\))?|-?\d+(?:\.\d+)?)`;

const CAST_FUNCTIONS: Record<string, string> = {
  int: "integer",
  integer: "integer",
  bigint: "integer",
  float: "float",
  double: "float",
  decimal: "float",
  numeric: "float",
  real: "float",
  text: "text",
  varchar: "text",
  char: "text",
  string: "text",
  date: "date",
  timestamp: "datetime",
  datetime: "datetime",
};

const KEYWORDS = new Set([
  "and",
  "or",
  "not",
  "true",
  "false",
  "case",
  "when",
  "then",
  "else",
  "end",
  "is",
  "null",
  "in",
  "like",
  "ilike",
  "between",
  "as",
  "select",
  "from",
  "where",
]);

const MAX_NESTING_DEPTH = 3;
const MAX_CONVERSION_ROUNDS = 5;

// a review helps only when the conversion rewrites much of a long formula
const LARGE_SOURCE_LENGTH = 120;
const LARGE_CHANGE_LENGTH = 20;

/** Keeps the positions of the source, so matches in the masked text map back to it. */
function maskLiterals(source: string) {
  return source.replace(
    /\[(?:[^\]\\]|\\.)*\]|"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.|'')*'/g,
    (match) =>
      match[0] + "x".repeat(match.length - 2) + match[match.length - 1],
  );
}

export function looksLikeSql(source: string) {
  const masked = maskLiterals(source);
  return SQL_SIGNALS.some((signal) => signal.test(masked));
}

/** Splits `text` where `maskedText` matches `separator`, so separators in texts don't count. */
function splitOutsideLiterals(
  text: string,
  maskedText: string,
  separator: RegExp,
) {
  const parts: string[] = [];
  let start = 0;
  for (const match of maskedText.matchAll(separator)) {
    parts.push(text.slice(start, match.index));
    start = match.index + match[0].length;
  }
  parts.push(text.slice(start));
  return parts;
}

const unescapeSqlText = (content: string) => content.replace(/''/g, "'");

/** Rewrites only a text that is one whole SQL literal, not a part like `'a' || b || 'c'`. */
const toDoubleQuotes = (text: string) =>
  text.replace(/^'((?:[^']|'')*)'$/s, (_, content: string) =>
    JSON.stringify(unescapeSqlText(content)),
  );

function getLikeFunctionName(pattern: string) {
  const isContains =
    pattern.startsWith("%") && pattern.endsWith("%") && pattern.length > 1;
  if (isContains) {
    return "contains";
  }
  if (pattern.endsWith("%")) {
    return "startsWith";
  }
  if (pattern.startsWith("%")) {
    return "endsWith";
  }
  return null;
}

function convertLike([operand, not, like, quotedPattern]: string[]) {
  const pattern = unescapeSqlText(quotedPattern.slice(1, -1));
  const text = pattern.replace(/^%/, "").replace(/%$/, "");
  if (/[%_]/.test(text)) {
    return null;
  }
  const value = JSON.stringify(text);
  const name = getLikeFunctionName(pattern);
  const isCaseInsensitive = /^ilike$/i.test(like);
  if (name === null) {
    // = and != are case-sensitive, so an ILIKE without a wildcard has no equivalent
    return isCaseInsensitive ? null : `${operand} ${not ? "!=" : "="} ${value}`;
  }
  const options = isCaseInsensitive ? `, "case-insensitive"` : "";
  if (!not) {
    return `${name}(${operand}, ${value}${options})`;
  }
  return name === "contains"
    ? `doesNotContain(${operand}, ${value}${options})`
    : `NOT ${name}(${operand}, ${value}${options})`;
}

// a whole CASE converts before its parts, which the next round converts
const RULES: SqlRule[] = [
  {
    pattern: /\bCASE\s+(WHEN\b[\s\S]+?)\bEND\b/gi,
    convert: ([body], [maskedBody]) => {
      if (/\bCASE\b/i.test(maskedBody)) {
        return null;
      }
      const args = splitOutsideLiterals(
        body,
        maskedBody,
        /\b(?:WHEN|THEN|ELSE)\b/gi,
      )
        .slice(1)
        .map((part) => toDoubleQuotes(part.trim()));
      return args.length >= 2 ? `case(${args.join(", ")})` : null;
    },
  },
  {
    pattern: new RegExp(String.raw`(${OPERAND})\s+IS\s+NOT\s+NULL\b`, "gi"),
    convert: ([operand]) => `notNull(${operand})`,
  },
  {
    pattern: new RegExp(String.raw`(${OPERAND})\s+IS\s+NULL\b`, "gi"),
    convert: ([operand]) => `isNull(${operand})`,
  },
  {
    pattern: new RegExp(
      String.raw`(${OPERAND})\s+(NOT\s+)?(I?LIKE)\s+('x*')`,
      "gi",
    ),
    convert: convertLike,
  },
  {
    pattern: new RegExp(
      String.raw`(${OPERAND})\s+(NOT\s+)?IN\s*\(([^()]*)\)`,
      "gi",
    ),
    // `AND in(…)` is the in() function that an earlier round can write
    convert: ([operand, not, values], [, , maskedValues]) => {
      if (/^(and|or|not)$/i.test(operand)) {
        return null;
      }
      const args = splitOutsideLiterals(values, maskedValues, /,/g)
        .map((value) => toDoubleQuotes(value.trim()))
        .join(", ");
      return `${not ? "notIn" : "in"}(${operand}, ${args})`;
    },
  },
  {
    pattern: new RegExp(
      String.raw`(${OPERAND})\s+BETWEEN\s+(${OPERAND})\s+AND\s+(${OPERAND})`,
      "gi",
    ),
    convert: ([operand, low, high]) =>
      `between(${operand}, ${toDoubleQuotes(low)}, ${toDoubleQuotes(high)})`,
  },
  {
    pattern: new RegExp(
      String.raw`CAST\s*\(\s*(${OPERAND})\s+AS\s+(\w+)[^)]*\)`,
      "gi",
    ),
    convert: ([operand, type]) => {
      const name = CAST_FUNCTIONS[type.toLowerCase()];
      return name ? `${name}(${operand})` : null;
    },
  },
  {
    // only a whole chain of simple operands, since a part of a chain gives a wrong concat
    pattern: new RegExp(
      String.raw`(?<!\|\|\s*)(${OPERAND}(?:\s*\|\|\s*${OPERAND})+)(?!\s*(?:\(|\|\|))`,
      "g",
    ),
    convert: ([chain], [maskedChain]) =>
      `concat(${splitOutsideLiterals(chain, maskedChain, /\s*\|\|\s*/g)
        .map(toDoubleQuotes)
        .join(", ")})`,
  },
  { pattern: /\bCOUNT\s*\(\s*\*\s*\)/gi, convert: () => "Count()" },
  { pattern: /\bCURRENT_DATE\b/gi, convert: () => "today()" },
  {
    pattern: /\b(CURRENT_TIMESTAMP|GETDATE\s*\(\s*\)|SYSDATE)\b/gi,
    convert: () => "now()",
  },
  { pattern: /<>/g, convert: () => "!=" },
  { pattern: /==/g, convert: () => "=" },
  { pattern: /&&/g, convert: () => "AND" },
];

const NULL_COMPARISON = new RegExp(
  String.raw`(${OPERAND})\s*(!?=|<>)\s*NULL\b`,
  "gi",
);

const BARE_WORD = /\b[A-Za-z_][\w.]*\b(?!\s*\()/g;

/** Column names by their SQL form, or null for a SQL form that two columns share. */
type ColumnIndex = Map<string, string | null>;

/** `customer_id` for "Customer ID". */
function toSqlName(name: string) {
  return name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "_")
    .replace(/^_|_$/g, "");
}

/** `products.id` for "Products → ID", while "Products ID" stays `products_id`. */
function toSqlPath(parts: string[]) {
  return parts.map(toSqlName).join(".");
}

function getSourceGroups(
  source: string,
  masked: string,
  match: RegExpExecArray,
) {
  const groups: string[] = [];
  let searchFrom = match.index;
  for (let index = 1; index < match.length; index++) {
    const group = match[index] ?? "";
    const start = masked.indexOf(group, searchFrom);
    if (start >= 0) {
      groups.push(source.slice(start, start + group.length));
      searchFrom = start + group.length;
    } else {
      groups.push(group);
    }
  }
  return groups;
}

function getColumnIndex(columnNames: readonly string[]): ColumnIndex {
  const index: ColumnIndex = new Map();
  for (const name of columnNames) {
    const sqlPath = toSqlPath(name.split("→"));
    index.set(sqlPath, index.has(sqlPath) ? null : name);
  }
  return index;
}

function getSqlFixes(
  source: string,
  columnIndex: ColumnIndex,
  depth: number,
): SqlFix[] {
  const masked = maskLiterals(source);
  const fixes: SqlFix[] = [];

  const addFix = (from: number, to: number, replacement: string | null) => {
    const overlaps = fixes.some((fix) => from < fix.to && to > fix.from);
    if (replacement === null || overlaps) {
      return;
    }
    if (source.slice(from, to) !== replacement) {
      fixes.push({ from, to, replacement });
    }
  };
  // the parts of a conversion, like the bare column names in a CASE condition, convert too
  const convertParts = (text: string | null) =>
    text !== null && depth < MAX_NESTING_DEPTH
      ? convertWithColumnIndex(text, columnIndex, depth + 1)
      : text;

  for (const match of masked.matchAll(NULL_COMPARISON)) {
    const [operand, operator] = getSourceGroups(source, masked, match);
    const name = operator === "=" ? "isNull" : "notNull";
    addFix(match.index, match.index + match[0].length, `${name}(${operand})`);
  }
  for (const rule of RULES) {
    for (const match of masked.matchAll(rule.pattern)) {
      const maskedGroups = match.slice(1).map((group) => group ?? "");
      const replacement = rule.convert(
        getSourceGroups(source, masked, match),
        maskedGroups,
      );
      addFix(
        match.index,
        match.index + match[0].length,
        convertParts(replacement),
      );
    }
  }

  for (const match of masked.matchAll(BARE_WORD)) {
    const word = match[0];
    const before = masked[match.index - 1];
    const isLiteralOrKeyword =
      KEYWORDS.has(word.toLowerCase()) ||
      before === "[" ||
      before === '"' ||
      before === "'";
    if (isLiteralOrKeyword) {
      continue;
    }
    const columnName = columnIndex.get(toSqlPath(word.split(".")));
    if (typeof columnName === "string") {
      addFix(match.index, match.index + word.length, `[${columnName}]`);
    }
  }

  return fixes;
}

function applySqlFixes(source: string, fixes: SqlFix[]) {
  return [...fixes]
    .sort((a, b) => b.from - a.from)
    .reduce(
      (text, fix) =>
        text.slice(0, fix.from) + fix.replacement + text.slice(fix.to),
      source,
    );
}

/**
 * Rewrites the SQL constructions in `source` that have a custom expression equivalent.
 * Bare SQL names like `customer_id` become columns from `columnNames`, like
 * `[Customer ID]`. The result can still be invalid, so the caller compiles it.
 */
export function convertSqlToExpression(
  source: string,
  columnNames: readonly string[],
) {
  return convertWithColumnIndex(source, getColumnIndex(columnNames), 0);
}

function convertWithColumnIndex(
  source: string,
  columnIndex: ColumnIndex,
  depth: number,
) {
  let result = source;
  for (let round = 0; round < MAX_CONVERSION_ROUNDS; round++) {
    const fixes = getSqlFixes(result, columnIndex, depth);
    if (fixes.length === 0) {
      break;
    }
    result = applySqlFixes(result, fixes);
  }
  return result;
}

/** Whitespace and letter case don't count, because Run formats the formula anyway. */
export function isLargeChange(before: string, after: string) {
  const normalize = (source: string) =>
    source.replace(/\s+/g, "").toLowerCase();
  const a = normalize(before);
  const b = normalize(after);
  if (a.length < LARGE_SOURCE_LENGTH) {
    return false;
  }
  let prefix = 0;
  while (prefix < a.length && prefix < b.length && a[prefix] === b[prefix]) {
    prefix++;
  }
  let suffix = 0;
  while (
    suffix < a.length - prefix &&
    suffix < b.length - prefix &&
    a[a.length - 1 - suffix] === b[b.length - 1 - suffix]
  ) {
    suffix++;
  }
  const changedLength = a.length - prefix - suffix;
  return changedLength >= LARGE_CHANGE_LENGTH;
}
