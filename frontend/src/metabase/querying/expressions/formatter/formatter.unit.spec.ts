/* eslint-disable jest/expect-expect */
import expression from "ts-dedent";

import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { compileExpression } from "../compile-expression";
import {
  expressions,
  fields,
  findField,
  measures,
  metrics,
  query,
  segments,
  stageIndex,
} from "../test/shared";
import { op, opt } from "../test/utils";

import { format, formatExpressionParts } from "./formatter";

function setup(
  printWidth: number,
  expressionMode: Lib.ExpressionMode = "expression",
) {
  async function assertFormatted(
    expressions: string | string[],
  ): Promise<void> {
    if (!Array.isArray(expressions)) {
      return assertFormatted([expressions]);
    }

    for (const source of expressions) {
      const options = {
        query,
        expressionMode,
        stageIndex,
      };

      const res = compileExpression({
        ...options,
        source,
        availableColumns: Lib.expressionableColumns(query, stageIndex),
      });

      if (res.error) {
        throw res.error;
      }

      const result = await format(res.expressionClause, {
        ...options,
        printWidth,
      });

      expect(result).toBe(source);
    }
  }
  return { assertFormatted };
}

describe("format", () => {
  describe("printWidth = 25", () => {
    const { assertFormatted } = setup(25);

    it("formats nested arithmetic expressions", async () => {
      await assertFormatted([
        expression`
          1 + 1
        `,
        expression`
          1 + 2 - 3 + 4 / 5
        `,
        expression`
          1 + 2 - 3 + 4 / (5 - 6)
        `,
        expression`
          111111111 + 22222222 -
            333333333 / 44444444
        `,
        expression`
          111111111 +
            22222222 +
            333333333 / 44444444
        `,
        expression`
          111111111 +
            22222222 +
            333333333 /
              4444444444444
        `,
        expression`
          111111111 + 22222222 -
            333333333 /
              (44444444 + 555555)
        `,
        expression`
          111111111 + 22222222 -
            (333333333 - 4444444)
        `,
        expression`
          1 + 2 + 3 * 4 * 5 + 6
        `,
        expression`
          90071992547409901
        `,
        expression`
          1 + 2 - (3 + 4)
        `,
        expression`
          1 - 2 + (3 - 4)
        `,
        expression`
          1 - 2 - 3 + 4
        `,
        expression`
          1 * 2 / (3 + 4)
        `,
        expression`
          1 / 2 * (3 / 4)
        `,
        expression`
          1 / 2 / 3 * 4
        `,
        expression`
          1 * (2 + 3)
        `,
        expression`
          1 * (2 - 3)
        `,
        expression`
          1 * (2 / 3)
        `,
        expression`
          1 / (2 + 3)
        `,
        expression`
          1 / (2 - 3)
        `,
        expression`
          1 / (2 / 3)
        `,
        expression`
          1 - (2 - 3)
        `,
      ]);
    });

    it("formats function calls", async () => {
      await assertFormatted([
        expression`
          concat(
            "http://mysite.com/user/",
            [User ID],
            "/"
          )
        `,
        expression`
          case(
            [Total] > 10,
            "GOOD",
            [Total] < 5,
            "BAD",
            "OK"
          )
        `,
        expression`
          Offset([Total], -1)
        `,
        expression`
          startsWith(
            [Product → Category],
            "A",
            "B"
          )
        `,
        expression`
          startsWith(
            [Product → Category],
            "A",
            "B",
            "case-insensitive"
          )
        `,
      ]);
    });

    it("formats chained function calls", async () => {
      await assertFormatted([
        expression`
          concat("a", "b")
          AND concat("c", "d")
          AND concat("e", "f")
          AND concat("g", "h")
        `,
        expression`
          concat("foo", "bar")
          AND concat("bar", "baz")
          AND concat("quu", "qux")
          OR concat("foo", "bar")
          AND concat("bar", "baz")
        `,
        expression`
          concat("foo", "bar")
          AND (
            concat("bar", "baz")
            AND concat(
              "quu",
              "qux"
            )
            OR concat("foo", "bar")
          )
          AND concat("bar", "baz")
        `,
        expression`
          concat(
            [User ID] > 12
            AND [Total] < 10,
            "GOOD",
            "OK",
            111111111 +
              22222222 +
              333333333
          )
        `,
      ]);
    });

    it("formats unary operators", async () => {
      const { assertFormatted } = setup(25, "filter");
      await assertFormatted([
        expression`
          NOT [Total] < 10
        `,
        expression`
          NOT [Total] <
            11111111111111
        `,
        expression`
          NOT [Total] <
            22222222222222 +
              33333333333333
        `,
        expression`
          NOT concat(
            [User → Name],
            "John"
          )
          OR [User ID] = 1
        `,
        expression`
          NOT (
            [Product ID] > 10
            AND [Tax] < 10
          )
        `,
      ]);
    });
  });

  describe("printWidth = 52", () => {
    const { assertFormatted } = setup(52);

    it("formats bigintegers", async () => {
      await assertFormatted([
        expression`
          922337203685477580855
        `,
        expression`
          -922337203685477580855
        `,
        expression`
          [ID] = -922337203685477580855
        `,
      ]);
    });
  });

  describe("printWidth = 52, aggregation mode", () => {
    const { assertFormatted } = setup(52, "aggregation");

    it("formats an aggregation with a condition", async () => {
      await assertFormatted([
        expression`
          Filtered(Sum([Total]), [Tax] > 5)
        `,
        expression`
          Filtered([Foo Metric], [Expensive Things])
        `,
        expression`
          Filtered(
            Sum([Total]) / Count(),
            [Tax] > 5 AND [Total] < 100
          )
        `,
        expression`
          Filtered(
            Filtered(Count(), [Tax] > 5),
            [Total] < 100
          )
        `,
      ]);
    });
  });

  describe("formats unknown references", () => {
    const metadata = createMockMetadata({
      databases: [
        // no database so metadata cannot reference anything
      ],
    });

    const provider = createMetadataProvider({ metadata });

    const otherQuery = Lib.fromJsQuery(
      provider,
      Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    );

    it.each([
      { result: "[Unknown Field]", parts: fields.orders.TOTAL },
      { result: "[Unknown Segment]", parts: segments.EXPENSIVE_THINGS },
      { result: "[Unknown Metric]", parts: metrics.FOO },
      { result: "[Unknown Measure]", parts: measures.BAR },
    ])("should format an unknown %s as %s", async ({ result, parts }) => {
      const clause = Lib.expressionClause(parts);

      const formatted = await format(clause, {
        query: otherQuery,
        stageIndex,
      });
      expect(formatted).toBe(result);
    });
  });
});

describe("if printWidth = Infinity, it should return the same results as the single-line formatter", () => {
  async function all(cases: {
    [source: string]: Lib.ExpressionParts | Lib.ExpressionArg;
  }) {
    for (const source in cases) {
      const expression = cases[source];
      expect(
        await formatExpressionParts(expression, {
          query,
          stageIndex,
        }),
      ).toBe(source);
    }
  }

  it("should format number literal", async () => {
    await all({
      "1": 1,
      "2": op("value", 2),
      "-42": -42,
      "-43": op("value", -43),
    });
  });

  it("should format boolean literals", async () => {
    await all({
      True: true,
      False: false,
    });
    await all({
      True: op("value", true),
      False: op("value", false),
    });
  });

  it("should format addition", async () => {
    await all({
      "1 + 2": op("+", 1, 2),
      "1 + 2 + 3": op("+", 1, 2, 3),
      "1 + -2 + 3": op("+", 1, -2, 3),
    });
  });

  it("should format operators ordered by precedence", async () => {
    await all({
      "1 * 2 + 3": op("+", op("*", 1, 2), 3),
      "1 + 2 * 3": op("+", 1, op("*", 2, 3)),
      "1 + 2 * 3 + 4": op("+", 1, op("*", 2, 3), 4),
      "1 + 2 + 3 * 4 * 5 + 6": op("+", 1, 2, op("*", 3, 4, 5), 6),
    });
  });

  it("should parenthesize operators with lower precedence", async () => {
    await all({
      "1 * (2 + 3)": op("*", 1, op("+", 2, 3)),
      "(1 + 2) * 3": op("*", op("+", 1, 2), 3),
    });
  });

  it("should format string literals", async () => {
    await all({
      '"foo bar"': "foo bar",
      '"hello world"': op("value", "hello world"),
      '""': op("value", ""),
    });
  });

  it("should format field references", async () => {
    await all({
      "[Subtotal]": fields.orders.SUBTOTAL,
      "[Tax] + [Subtotal]": op("+", fields.orders.TAX, fields.orders.SUBTOTAL),
      "1 + [Subtotal]": op("+", 1, fields.orders.SUBTOTAL),
      "[User ID]": fields.orders.USER_ID,
      "[User → Name]": fields.people.NAME,
    });
  });

  it("should format function calls", async () => {
    await all({
      "now()": op("now"),
      "trim([User → Name])": op("trim", fields.people.NAME),
      'coalesce([User → Name], ",")': op("coalesce", fields.people.NAME, ","),
      'concat("http://mysite.com/user/", [User ID], "/")': op(
        "concat",
        "http://mysite.com/user/",
        fields.orders.USER_ID,
        "/",
      ),
      "text([User ID])": op("text", fields.orders.USER_ID),
      'integer("10")': op("integer", "10"),
      'date("2025-03-20")': op("date", "2025-03-20"),
    });
  });

  it("should format case/if statements", async () => {
    await all({
      'case([Total] > 10, "GOOD", [Total] < 5, "BAD", "OK")': op(
        "case",
        op(">", fields.orders.TOTAL, 10),
        "GOOD",
        op("<", fields.orders.TOTAL, 5),
        "BAD",
        "OK",
      ),
      'if([Total] > 10, "GOOD", [Total] < 5, "BAD", "OK")': op(
        "if",
        op(">", fields.orders.TOTAL, 10),
        "GOOD",
        op("<", fields.orders.TOTAL, 5),
        "BAD",
        "OK",
      ),
    });
  });

  it("should format addition of a string to a number", async () => {
    await all({
      [`"Hell" + 1`]: op("+", "Hell", 1),
    });
  });

  it("should give priority multiply and division without parenthesis", async () => {
    await all({
      "floor([Total]) / ceil([Product → Price]) * round([Tax])": op(
        "*",
        op(
          "/",
          op("floor", fields.orders.TOTAL),
          op("ceil", fields.products.PRICE),
        ),
        op("round", fields.orders.TAX),
      ),
    });
  });

  it("should handle priority for addition and subtraction without parenthesis", async () => {
    await all({
      "floor([Total]) - ceil([Product → Price]) + round([Tax])": op(
        "+",
        op(
          "-",
          op("floor", fields.orders.TOTAL),
          op("ceil", fields.products.PRICE),
        ),
        op("round", fields.orders.TAX),
      ),
      "floor([Total]) - (ceil([Product → Price]) + round([Tax]))": op(
        "-",
        op("floor", fields.orders.TOTAL),
        op(
          "+",
          op("ceil", fields.products.PRICE),
          op("round", fields.orders.TAX),
        ),
      ),
    });
  });

  it("should handle contains and doesNotContain with and without options", async () => {
    await all({
      'contains([Product → Ean], "A", "B")': op(
        "contains",
        fields.products.EAN,
        "A",
        "B",
      ),
      'contains([Product → Ean], "A", "B", "case-insensitive")': opt(
        "contains",
        { "case-sensitive": false },
        fields.products.EAN,
        "A",
        "B",
      ),
      'doesNotContain([User → Name], "A", "B")': op(
        "does-not-contain",
        fields.people.NAME,
        "A",
        "B",
      ),
      'doesNotContain([User → Name], "A", "B", "case-insensitive")': opt(
        "does-not-contain",
        { "case-sensitive": false },
        fields.people.NAME,
        "A",
        "B",
      ),
    });
  });

  it("should handle startsWith and endsWith with and without options", async () => {
    await all({
      'startsWith([Product → Category], "A", "B")': op(
        "starts-with",
        fields.products.CATEGORY,
        "A",
        "B",
      ),
      'startsWith([Product → Category], "A", "B", "case-insensitive")': opt(
        "starts-with",
        { "case-sensitive": false },
        fields.products.CATEGORY,
        "A",
        "B",
      ),
      'endsWith([Product → Category], "A", "B")': op(
        "ends-with",
        fields.products.CATEGORY,
        "A",
        "B",
      ),
      'endsWith([Product → Category], "A", "B", "case-insensitive")': opt(
        "ends-with",
        { "case-sensitive": false },
        fields.products.CATEGORY,
        "A",
        "B",
      ),
    });
  });

  it("should format comparisons", async () => {
    await all({
      "[Total] < 10": op("<", fields.orders.TOTAL, 10),
      "floor([Total]) < 10": op("<", op("floor", fields.orders.TOTAL), 10),
      "between([Subtotal], 1, 2)": op("between", fields.orders.SUBTOTAL, 1, 2),
    });
  });

  it("should format unary operators", async () => {
    await all({
      "NOT [Total] < 10": op("not", op("<", fields.orders.TOTAL, 10)),
    });
  });

  it("should format logical operators", async () => {
    await all({
      "[Total] < 10 AND [Tax] >= 1": op(
        "and",
        op("<", fields.orders.TOTAL, 10),
        op(">=", fields.orders.TAX, 1),
      ),
    });
  });

  it("should format date functions", async () => {
    await all({
      'interval([Created At], -1, "month")': op(
        "time-interval",
        fields.orders.CREATED_AT,
        -1,
        "month",
      ),
      'intervalStartingFrom([Created At], -1, "month", -2, "years")': op(
        "relative-time-interval",
        fields.orders.CREATED_AT,
        -1,
        "month",
        -2,
        "years",
      ),
    });
  });

  it("should format segments", async () => {
    await all({
      "[Expensive Things]": segments.EXPENSIVE_THINGS,
      "NOT [Expensive Things]": op("not", segments.EXPENSIVE_THINGS),
      "NOT NOT [Expensive Things]": op(
        "not",
        op("not", segments.EXPENSIVE_THINGS),
      ),
    });
  });

  it("should format complex expressions", async () => {
    await all({
      "NOT between([Subtotal], 3, 14) OR [Expensive Things]": op(
        "or",
        op("not", op("between", fields.orders.SUBTOTAL, 3, 14)),
        segments.EXPENSIVE_THINGS,
      ),
    });
  });

  it("should format is-null and not-null", async () => {
    await all({
      "isNull([Tax])": op("is-null", fields.orders.TAX),
      "notNull([Tax])": op("not-null", fields.orders.TAX),
      "NOT isNull([Tax])": op("not", op("is-null", fields.orders.TAX)),
      "NOT notNull([Tax])": op("not", op("not-null", fields.orders.TAX)),
    });
  });

  it("should format is-empty and not-empty", async () => {
    await all({
      "isEmpty([User → Name])": op("is-empty", fields.people.NAME),
      "notEmpty([User → Name])": op("not-empty", fields.people.NAME),
      "NOT isEmpty([User → Name])": op(
        "not",
        op("is-empty", fields.people.NAME),
      ),
    });
  });

  it("should format single-value string filters with options", async () => {
    await all({
      'contains([User → Name], "MULLER", "case-insensitive")': opt(
        "contains",
        { "case-sensitive": false },
        fields.people.NAME,
        "MULLER",
      ),
      'doesNotContain([Product → Title], "Wallet", "case-insensitive")': opt(
        "does-not-contain",
        { "case-sensitive": false },
        fields.products.TITLE,
        "Wallet",
      ),
    });
  });

  it("should format comparisons between two columns", async () => {
    await all({
      "[Total] < [Subtotal]": op(
        "<",
        fields.orders.TOTAL,
        fields.orders.SUBTOTAL,
      ),
      "[Total] < [Product → Price]": op(
        "<",
        fields.orders.TOTAL,
        fields.products.PRICE,
      ),
    });
  });

  it("should format the include-current option of interval", async () => {
    await all({
      'interval([Created At], -30, "day", "include-current")': opt(
        "time-interval",
        { "include-current": true },
        fields.orders.CREATED_AT,
        -30,
        "day",
      ),
    });
  });

  it("should format Median and Percentile with the discrete option", async () => {
    await all({
      "Median([Total])": op("median", fields.orders.TOTAL),
      'Median([Total], "discrete")': opt(
        "median",
        { "percentile-type": "discrete" },
        fields.orders.TOTAL,
      ),
      "Percentile([Total], 0.9)": op("percentile", fields.orders.TOTAL, 0.9),
      'Percentile([Total], 0.9, "discrete")': opt(
        "percentile",
        { "percentile-type": "discrete" },
        fields.orders.TOTAL,
        0.9,
      ),
    });
  });

  it("should format aggregation functions", async () => {
    await all({
      "Count()": op("count"),
      "Sum([Total])": op("sum", fields.orders.TOTAL),
      "1 - Count()": op("-", 1, op("count")),
      "Sum([Total] * 2)": op("sum", op("*", fields.orders.TOTAL, 2)),
      "1 - Sum([Total] * 2)": op(
        "-",
        1,
        op("sum", op("*", fields.orders.TOTAL, 2)),
      ),
      "1 - Sum([Total] * 2) / Count()": op(
        "-",
        1,
        op("/", op("sum", op("*", fields.orders.TOTAL, 2)), op("count")),
      ),
      "Share([Total] > 50)": op("share", op(">", fields.orders.TOTAL, 50)),
      "CountIf([Total] > 50)": op(
        "count-where",
        op(">", fields.orders.TOTAL, 50),
      ),
      "SumIf([Total] > 50)": op("sum-where", op(">", fields.orders.TOTAL, 50)),
      "Average(coalesce([Total], [Tax]))": op(
        "avg",
        op("coalesce", fields.orders.TOTAL, fields.orders.TAX),
      ),
      "CountIf([Total] + [Tax] < 52)": op(
        "count-where",
        op("<", op("+", fields.orders.TOTAL, fields.orders.TAX), 52),
      ),
      "DistinctIf([User ID], [Total] > 50)": op(
        "distinct-where",
        fields.orders.USER_ID,
        op(">", fields.orders.TOTAL, 50),
      ),
      "Filtered(Sum([Total]), [Tax] > 5)": op(
        "filtered",
        op("sum", fields.orders.TOTAL),
        op(">", fields.orders.TAX, 5),
      ),
      "Filtered(Sum([Total]) / Count(), [Tax] > 5)": op(
        "filtered",
        op("/", op("sum", fields.orders.TOTAL), op("count")),
        op(">", fields.orders.TAX, 5),
      ),
      "Filtered([Foo Metric], [Tax] > 5)": op(
        "filtered",
        metrics.FOO,
        op(">", fields.orders.TAX, 5),
      ),
    });

    // This used to work but we no longer seem to support direct field references
    // by field id.
    // [
    //   "CountIf(49 <= [Total])",
    //   ["count-where", ["<=", 49, total]],
    //   "count-where aggregation with left-hand-side literal",
    // ],
  });

  it("should format metrics", async () => {
    await all({
      "[Foo Metric]": metrics.FOO,
    });
  });

  it("should format measures", async () => {
    await all({
      "[Bar Measure]": measures.BAR,
    });
  });

  it("should format the mode options for datetime functions", async () => {
    await all({
      'datetime(55, "unixSeconds")': opt(
        "datetime",
        { mode: "unix-seconds" },
        55,
      ),
    });

    await all({
      'datetime("2025-03-20", "iso")': opt(
        "datetime",
        { mode: "iso" },
        "2025-03-20",
      ),
    });
  });

  it("should format expressions", async () => {
    await all({
      "[bool]": expressions.BOOL,
      "[foo]": expressions.FOO,
    });
  });
});

it("should format escaped regex characters (metabase#56596)", async () => {
  const { assertFormatted } = setup(Infinity);
  await assertFormatted([
    // "foo \s bar"
    expression`
      "foo \\s bar"
    `,
    // "^[Default]\s(.*?)\s-\s"
    expression`
     "^\\[Default\\]\\s(.*?)\\s-\\s"
    `,
    // "\\"
    expression`
      "\\\\"
    `,
    // "\n\r\t\v\f\b"
    expression`
      "\\n\\r\\t\\v\\f\\b"
    `,
  ]);
});

it("should keep the discrete option of Median and Percentile through compile and format", async () => {
  const { assertFormatted } = setup(Infinity, "aggregation");
  await assertFormatted([
    "Median([Total])",
    'Median([Total], "discrete")',
    "Percentile([Total], 0.9)",
    'Percentile([Total], 0.9, "discrete")',
  ]);
});

describe("compile → format round-trip of column references", () => {
  async function compileAndFormat({
    source,
    query,
  }: {
    source: string;
    query: Lib.Query;
  }) {
    const options = {
      query,
      stageIndex,
      expressionMode: "expression" as const,
    };
    const res = compileExpression({
      ...options,
      source,
      availableColumns: Lib.expressionableColumns(query, stageIndex),
    });

    if (res.error) {
      throw res.error;
    }

    const formatted = await format(res.expressionClause, {
      ...options,
      printWidth: Infinity,
    });

    return { expressionParts: res.expressionParts, formatted };
  }

  it("should resolve expressions whose names differ only by case", async () => {
    const names = ["FOO", "foo", "Foo", "FoO"];
    const caseQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: names.map((name) => ({
            name,
            value: { type: "literal", value: name },
          })),
        },
      ],
    });

    for (const name of names) {
      const source = `[${name}]`;
      const { expressionParts, formatted } = await compileAndFormat({
        source,
        query: caseQuery,
      });

      expect(expressionParts).toEqual(findField(caseQuery, name));
      expect(formatted).toBe(source);
    }
  });

  it("should resolve joined columns written with any separator or case", async () => {
    const sources = [
      "[Product → Title]",
      "[Product.Title]",
      "[product → title]",
      "[product.title]",
    ];

    for (const source of sources) {
      const { expressionParts, formatted } = await compileAndFormat({
        source,
        query,
      });

      expect(expressionParts).toEqual(fields.products.TITLE);
      expect(formatted).toBe("[Product → Title]");
    }
  });
});
