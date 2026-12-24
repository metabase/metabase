import * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { query, stageIndex } from "../test/shared";

import { diagnose, diagnoseAndCompile } from "./diagnostics";

describe("diagnostics", () => {
  describe("diagnose", () => {
    function setup({
      expression,
      expressionMode = "expression",
      database,
    }: {
      expression: string;
      expressionMode?: Lib.ExpressionMode;
      database?: Pick<Database, "features">;
    }) {
      return diagnose({
        source: expression,
        expressionMode,
        query,
        stageIndex,
        availableColumns: Lib.expressionableColumns(query, stageIndex),
        database,
      });
    }

    function err(
      expression: string,
      expressionMode: Lib.ExpressionMode = "expression",
      database?: Pick<Database, "features">,
    ) {
      return setup({ expression, expressionMode, database })?.message;
    }

    it("should catch mismatched parentheses after function", () => {
      expect(err("FLOOR [Price]/2)")).toBe(
        "Expecting an opening parenthesis after function FLOOR",
      );
      expect(err("LOWER [Vendor]")).toBe(
        "Expecting an opening parenthesis after function LOWER",
      );
    });

    it("should catch missing parentheses", () => {
      expect(err("(")).toBe("Expecting a closing parenthesis");
      expect(err("(()")).toBe("Expecting a closing parenthesis");
      expect(err("((()")).toBe("Expecting a closing parenthesis");

      expect(err(")")).toBe("Expecting an opening parenthesis");
      expect(err("())")).toBe("Expecting an opening parenthesis");
      expect(err("()))")).toBe("Expecting an opening parenthesis");
    });

    it("should catch invalid characters", () => {
      expect(err("[Price] / #")).toBe("Unexpected character: #");
    });

    it("should catch unterminated string literals", () => {
      expect(err('[Category] = "widget')).toBe("Missing closing string quote");
    });

    it("should catch unterminated field reference", () => {
      expect(err("[Price / 2")).toBe("Missing a closing bracket");
    });

    it("should show the correct number of CASE arguments in a custom expression", () => {
      expect(err("CASE([Total] > 0)")).toBe("CASE expects 2 arguments or more");
    });

    it("should show the correct number of function arguments in a custom expression", () => {
      expect(err("between([Tax])", "filter")).toBe(
        "Function between expects 3 arguments",
      );
    });

    describe("sibling tokens validation", () => {
      const left = ["[Total]", '"string"', "42", "(10 + 5)", "true"];
      const right = [
        ["[Total]", "[Total]"],
        ['"string"', '"string"'],
        ["42", "42"],
        ["(10 + 5)", "("],
        ["tax", "tax"],
        ["ceil(10.5)", "ceil"],
      ];

      for (const leftToken of left) {
        for (const [rightToken, errToken] of right) {
          it(`should catch mismatched adjacent tokens in: ${leftToken} ${rightToken}`, () => {
            expect(err(`${leftToken} ${rightToken}`)).toBe(
              `Expecting operator but got ${errToken} instead`,
            );
          });

          it(`should catch mismatched adjacent tokens in: concat(${leftToken} ${rightToken})`, () => {
            expect(err(`concat(${leftToken} ${rightToken})`)).toBe(
              `Expecting operator but got ${errToken} instead`,
            );
          });

          it(`should catch mismatched adjacent tokens in: 2 * (${leftToken} ${rightToken})`, () => {
            expect(err(`2 * (${leftToken} ${rightToken})`)).toBe(
              `Expecting operator but got ${errToken} instead`,
            );
          });
        }
      }
    });

    it("should catch unknown functions", () => {
      expect(err("unknown()")).toBe("Unknown function unknown");
    });

    describe("arg count validation", () => {
      it("should catch mismatched number of function parameters", () => {
        expect(err(`between()`)).toBe("Function between expects 3 arguments");
        expect(err(`between(1)`)).toBe("Function between expects 3 arguments");
        expect(err(`between(1, 2)`)).toBe(
          "Function between expects 3 arguments",
        );
        expect(err(`between(1, 2, 3, 4)`)).toBe(
          "Function between expects 3 arguments",
        );
      });

      it("should accept substring without length argument", () => {
        expect(err(`substring("foo", 1)`)).toBeUndefined();
        expect(err(`substring("foo", 1, 2)`)).toBeUndefined();
      });

      it("should reject substring with option tokens or too many arguments", () => {
        expect(err(`substring("foo", 1, "case-insensitive")`)).toBe(
          "Types are incompatible: substring expects an integer as the 3rd parameter.",
        );
        expect(err(`substring("foo", 1, 2, "case-insensitive")`)).toBe(
          "Function substring expects 3 arguments",
        );
        expect(err(`substring("foo", 1, 2, 3)`)).toBe(
          "Function substring expects 3 arguments",
        );
        expect(err(`substring("foo")`)).toBe(
          "Function substring expects 2 arguments",
        );
      });

      it("should accept multiple arguments for number operators", () => {
        expect(err(`1 + 2 + 3 + 4`)).toBeUndefined();
      });

      it("should accept multiple arguments for logical operators", () => {
        expect(
          err(`([Tax] > 2) and ([Tax] > 3) and ([Tax] > 4) and ([Tax] > 5)`),
        ).toBeUndefined();
      });

      it("should accept a parenthesized OR inside an AND in filter mode", () => {
        expect(
          err("([ID] > 2 OR [Subtotal] = 100) and [Tax] < 4", "filter"),
        ).toBeUndefined();
        expect(err("([ID] > 2 OR [Subtotal] = 100) and", "filter")).toBe(
          "Expected expression",
        );
      });

      it("should reject non-boolean expressions in filter mode", () => {
        expect(err("[Tax] * 22", "filter")).toBe("Types are incompatible.");
        expect(err("3.14159", "filter")).toBe("Types are incompatible.");
        expect(err('"TheAnswer"', "filter")).toBe("Types are incompatible.");
        expect(err("[Total] > 10", "filter")).toBeUndefined();
      });

      it.each(["in", "notIn"])(
        "should reject multi-arg function calls without options when there is not enough arguments",
        (fn) => {
          expect(err(`${fn}()`)).toBe(
            `Function ${fn} expects at least 2 arguments`,
          );
          expect(err(`${fn}("foo")`)).toBe(
            `Function ${fn} expects at least 2 arguments`,
          );
          expect(err(`${fn}("foo", "bar")`)).toBeUndefined();
          expect(err(`${fn}("foo", "bar", "baz")`)).toBeUndefined();
        },
      );

      it.each(["contains", "doesNotContain", "startsWith", "endsWith"])(
        "should reject when there is not enough arguments for %s",
        (fn) => {
          expect(err(`${fn}()`)).toBe(
            `Function ${fn} expects at least 2 arguments`,
          );
          expect(err(`${fn}("foo")`)).toBe(
            `Function ${fn} expects at least 2 arguments`,
          );

          expect(err(`${fn}("foo", "bar")`)).toBeUndefined();

          expect(err(`${fn}("case-insensitive")`)).toBe(
            `Function ${fn} expects at least 2 arguments`,
          );

          expect(err(`${fn}("foo", "case-insensitive")`)).toBe(
            `Function ${fn} expects at least 2 arguments`,
          );

          expect(
            err(`${fn}("foo", "bar", "case-insensitive")`),
          ).toBeUndefined();

          expect(
            err(`${fn}("foo", "bar", "baz", "case-insensitive")`),
          ).toBeUndefined();
        },
      );

      it("should accept the discrete option for Median and Percentile", () => {
        expect(err(`Median([Total])`, "aggregation")).toBeUndefined();
        expect(
          err(`Median([Total], "discrete")`, "aggregation"),
        ).toBeUndefined();
        expect(
          err(`Percentile([Total], 0.9, "discrete")`, "aggregation"),
        ).toBeUndefined();
      });

      it.each([
        `"case-insensitive"`,
        `"include-current"`,
        `"continuous"`,
        `"Discrete"`,
        "0.5",
      ])(
        "should reject %s as the trailing argument of Median and Percentile",
        (arg) => {
          expect(err(`Median([Total], ${arg})`, "aggregation")).toBe(
            "Function Median expects 1 argument",
          );
          expect(err(`Percentile([Total], 0.9, ${arg})`, "aggregation")).toBe(
            "Function Percentile expects 2 arguments",
          );
        },
      );

      it("should reject when there is not enough arguments for interval", () => {
        expect(err(`interval()`)).toBe(`Function interval expects 3 arguments`);
        expect(err(`interval([Created At])`)).toBe(
          `Function interval expects 3 arguments`,
        );

        expect(err(`interval([Created At], 1)`)).toBe(
          `Function interval expects 3 arguments`,
        );

        expect(err(`interval("include-current")`)).toBe(
          `Function interval expects 3 arguments`,
        );

        expect(err(`interval("foo", "include-current")`)).toBe(
          `Function interval expects 3 arguments`,
        );

        expect(err(`interval([Created At], 1, "month")`)).toBeUndefined();

        expect(
          err(`interval([Created At], 1, "month", "include-current")`),
        ).toBeUndefined();
      });

      it.each(["week", "weekday"])(
        "should reject when there is not enough arguments for %s",
        (fn) => {
          expect(err(`${fn}()`)).toBe(`Function ${fn} expects 1 argument`);
          expect(err(`${fn}([Created At])`)).toBeUndefined();
          expect(err(`${fn}([Created At], "US")`)).toBeUndefined();
        },
      );

      it("should allow any number of arguments in a variadic function", () => {
        expect(err(`concat("foo", "bar")`)).toBeUndefined();
        expect(err(`concat("foo", "bar", "baz")`)).toBeUndefined();
        expect(err(`concat("foo", "bar", "baz", "quu")`)).toBeUndefined();
      });
    });

    describe("arg validation", () => {
      describe("substring", () => {
        it("should reject substring with index <= 0", () => {
          expect(err(`substring("foo", 0, 1)`)).toBe(
            "Expected positive integer but found 0",
          );
          expect(err(`substring("foo", -1, 1)`)).toBe(
            "Expected positive integer but found -1",
          );
        });

        it("should accept substring with index >= 1", () => {
          expect(err(`substring("foo", 1, 1)`)).toBeUndefined();
          expect(err(`substring("foo", 2, 1)`)).toBeUndefined();
        });
      });

      describe("split-part", () => {
        it("should reject split-part with index <= 0", () => {
          expect(err(`splitPart("foo", "/", 0)`)).toBe(
            "Expected positive integer but found 0",
          );
          expect(err(`splitPart("foo", "/" ,-1)`)).toBe(
            "Expected positive integer but found -1",
          );
        });

        it("should accept substring with index >= 1", () => {
          expect(err(`splitPart("foo", "/", 1)`)).toBeUndefined();
          expect(err(`splitPart("foo", "/", 2)`)).toBeUndefined();
        });
      });

      describe("offset", () => {
        it("should reject offset with offset = 0", () => {
          expect(err(`Offset([Total], 0)`, "aggregation")).toBe(
            "Row offset cannot be zero",
          );
        });

        it("should accept offset with offset != 0", () => {
          expect(err(`Offset([Total], -2)`, "aggregation")).toBeUndefined();
          expect(err(`Offset([Total], -1)`, "aggregation")).toBeUndefined();
          expect(err(`Offset([Total], 1)`, "aggregation")).toBeUndefined();
          expect(err(`Offset([Total], 2)`, "aggregation")).toBeUndefined();
        });
      });
    });

    describe("Filtered", () => {
      it("should accept an aggregation expression with a condition", () => {
        expect(
          err("Filtered(Sum([Total]), [Tax] > 5)", "aggregation"),
        ).toBeUndefined();
        expect(
          err("Filtered(Sum([Total]) / Count(), [Tax] > 5)", "aggregation"),
        ).toBeUndefined();
        expect(
          err(
            "Filtered(Filtered(Count(), [Tax] > 5), [Total] < 100)",
            "aggregation",
          ),
        ).toBeUndefined();
        expect(
          err("Filtered(CumulativeSum([Total]), [Tax] > 5)", "aggregation"),
        ).toBeUndefined();
      });

      it("should reject a first argument that does not aggregate", () => {
        expect(err("Filtered([Total], [Tax] > 5)", "aggregation")).toBe(
          "No aggregation found in: Total. Use functions like Sum() or custom Metrics",
        );
      });

      it("should reject an aggregation function around it", () => {
        expect(err("Sum(Filtered(Count(), [Tax] > 5))", "aggregation")).toBe(
          "Embedding Filtered in aggregation functions is not supported",
        );
      });

      it("should reject an aggregation in its condition", () => {
        expect(err("Filtered(Count(), Sum([Total]) > 5)", "aggregation")).toBe(
          "Embedding Sum in aggregation functions is not supported",
        );
      });

      it("should be rejected outside of aggregations", () => {
        expect(err("Filtered(Sum([Total]), [Tax] > 5)", "expression")).toBe(
          "Aggregations like Filtered are not allowed when building a custom expression",
        );
        expect(err("Filtered(Sum([Total]), [Tax] > 5)", "filter")).toBe(
          "Aggregations like Filtered are not allowed when building a custom filter",
        );
      });
    });

    it("should reject unsupported function (metabase#39773)", () => {
      const database = createSampleDatabase({ features: ["left-join"] });

      expect(err(`percentile(1, 2)`, "expression", database)).toBe(
        "Unsupported function Percentile",
      );
    });

    it("should correctly pass along the position of the error", () => {
      const database = createSampleDatabase({ features: ["left-join"] });

      const error = setup({
        expression: `10 + percentile(1, 2)`,
        expressionMode: "expression",
        database,
      });

      expect(error?.pos).toBe(5);
      expect(error?.len).toBe(10);
    });

    it("should reject comparison operator with non-field operand", () => {
      expect(err("1 < 2")).toBe("Expecting field but found 1");
      expect(err("1 <= 2")).toBe("Expecting field but found 1");
      expect(err("1 > 2")).toBe("Expecting field but found 1");
      expect(err("1 >= 2")).toBe("Expecting field but found 1");
      expect(err("1 = 2")).toBe("Expecting field but found 1");
      expect(err("1 != 2")).toBe("Expecting field but found 1");

      expect(err("[Tax] < 2")).toBeUndefined();
      expect(err("[Tax] <= 2")).toBeUndefined();
      expect(err("[Tax] <= 2")).toBeUndefined();
      expect(err("[Tax] >= 2")).toBeUndefined();
      expect(err("[Tax] = 2")).toBeUndefined();
      expect(err("[Tax] != 2")).toBeUndefined();

      expect(err(`[Product → Category] < "abc"`)).toBeUndefined();
      expect(err(`lower([Product → Category]) < "abc"`)).toBeUndefined();
      expect(err(`"abc" <= [Product → Category]`)).toBeUndefined();
      expect(err(`"abc" <= lower([Product → Category])`)).toBeUndefined();
      expect(err(`[Product → Category] = true`)).toBeUndefined();
    });

    it("should reject a CASE expression with only one argument", () => {
      expect(err("case([Total] > 0)")).toBe("CASE expects 2 arguments or more");
    });

    it("should accept top-level literals", () => {
      expect(err(`1`)).toBeUndefined();
      expect(err(`"foo"`)).toBeUndefined();
      expect(err(`true`)).toBeUndefined();
    });

    describe("mathematical notation", () => {
      it.each([
        "1E",
        "1e",
        "1.2E",
        "1.2e",
        "1E+",
        "1e+",
        "1.2E+",
        "1.2e+",
        "1E-",
        "1e-",
        "1.2E-",
        "1.2e-",
        "1.2e-",
        ".1E",
        ".1e",
        ".1E+",
        ".1e+",
        ".1E-",
        ".1e-",
        ".1E-",
        "2e",
        "3e+",
        "4E-",
        "4E-",
      ])("handles missing exponents for %s", (expression) => {
        expect(err(expression)).toBe("Missing exponent");
      });
    });

    describe("string quotes", () => {
      it.each([`"single`, `'double`, `"foo\\"`, `'foo\\'`])(
        "reject missing string quotes for %s",
        (expression) => {
          expect(err(expression)).toBe("Missing closing string quote");
        },
      );
    });

    describe("field quotes", () => {
      it.each([
        `[foo`,
        `[foo \\[`,
        `[foo \\]`,
        `[foo \\] bar`,
        `[foo \\[ bar`,
        `[foo \\[ bar \\]`,
      ])("reject missing closing field quotes for %s", (expression) => {
        expect(err(expression)).toBe("Missing a closing bracket");
      });

      it("should reject missing field quotes for foo]", () => {
        expect(err("foo]")).toMatch(/^Missing an opening bracket for /);
      });

      it.each([`[`, `[]`])("reject missing field name for %s", (expression) => {
        expect(err(expression)).toBe("Expected a field name");
      });

      it.each([`"]"`, `']'`, `concat("[", "]")`, `concat("[", [Total], "]")`])(
        "should accept strings containing brackets, like %s (metabase#82328)",
        (expression) => {
          expect(err(expression)).toBeUndefined();
        },
      );
    });

    describe("bad tokens", () => {
      it.each([`.`, `1°`, `@`, `#`, `%`, `@`, `(])`])(
        "should reject bad tokens like %s",
        (expression) => {
          expect(err(expression)).toMatch(/^Unexpected character/);
        },
      );

      it.each([`$#`, `$#@`, `$#@$`, `$#@$#`])(
        "should reject bad tokens like %s",
        (expression) => {
          expect(err(expression)).toMatch(/^Invalid expression/);
        },
      );
    });

    describe("double commas", () => {
      it("should reject repeated commas", () => {
        expect(err(`concat("foo",, "bar")`)).toBe(
          "Expected expression but got: ,",
        );
        expect(err(`concat("foo", , "bar")`)).toBe(
          "Expected expression but got: ,",
        );
        expect(err(`concat("foo",,, "bar")`)).toBe(
          "Expected expression but got: ,",
        );
      });
    });

    it("should reject aggregations functions in expression mode", () => {
      const mode = "expression";
      expect(err("CumulativeCount([Total])", mode)).toBe(
        "Aggregations like CumulativeCount are not allowed when building a custom expression",
      );
      expect(err("CumulativeSum([Total])", mode)).toBe(
        "Aggregations like CumulativeSum are not allowed when building a custom expression",
      );
      expect(err("Count([Total])", mode)).toBe(
        "Aggregations like Count are not allowed when building a custom expression",
      );
      expect(err("Sum([Total])", mode)).toBe(
        "Aggregations like Sum are not allowed when building a custom expression",
      );
      expect(err("Distinct([Total])", mode)).toBe(
        "Aggregations like Distinct are not allowed when building a custom expression",
      );
      expect(err("Average([Total])", mode)).toBe(
        "Aggregations like Average are not allowed when building a custom expression",
      );
      expect(err("Median([Total])", mode)).toBe(
        "Aggregations like Median are not allowed when building a custom expression",
      );
      expect(err("Min([Total])", mode)).toBe(
        "Aggregations like Min are not allowed when building a custom expression",
      );
      expect(err("Max([Total])", mode)).toBe(
        "Aggregations like Max are not allowed when building a custom expression",
      );
      expect(err("Share([Total] = 10)", mode)).toBe(
        "Aggregations like Share are not allowed when building a custom expression",
      );
      expect(err("CountIf([Total] = 10)", mode)).toBe(
        "Aggregations like CountIf are not allowed when building a custom expression",
      );
      expect(err("DistinctIf([Total], [Tax] = 10)", mode)).toBe(
        "Aggregations like DistinctIf are not allowed when building a custom expression",
      );
      expect(err("SumIf([Total], [Tax] = 10)", mode)).toBe(
        "Aggregations like SumIf are not allowed when building a custom expression",
      );
      expect(err("Variance([Total])", mode)).toBe(
        "Aggregations like Variance are not allowed when building a custom expression",
      );
      expect(err("Percentile([Total], 0.9)", mode)).toBe(
        "Aggregations like Percentile are not allowed when building a custom expression",
      );
    });

    it("should reject aggregations functions in filter mode", () => {
      const mode = "filter";
      expect(err("CumulativeCount([Total] > 1)", mode)).toBe(
        "Aggregations like CumulativeCount are not allowed when building a custom filter",
      );
      expect(err("CumulativeSum([Total] > 1)", mode)).toBe(
        "Aggregations like CumulativeSum are not allowed when building a custom filter",
      );
      expect(err("Count([Total] > 1)", mode)).toBe(
        "Aggregations like Count are not allowed when building a custom filter",
      );
      expect(err("Sum([Total])", mode)).toBe(
        "Aggregations like Sum are not allowed when building a custom filter",
      );
      expect(err("Distinct([Total])", mode)).toBe(
        "Aggregations like Distinct are not allowed when building a custom filter",
      );
      expect(err("Average([Total])", mode)).toBe(
        "Aggregations like Average are not allowed when building a custom filter",
      );
      expect(err("Median([Total])", mode)).toBe(
        "Aggregations like Median are not allowed when building a custom filter",
      );
      expect(err("Min([Total])", mode)).toBe(
        "Aggregations like Min are not allowed when building a custom filter",
      );
      expect(err("Max([Total])", mode)).toBe(
        "Aggregations like Max are not allowed when building a custom filter",
      );
      expect(err("Share([Total] = 10)", mode)).toBe(
        "Aggregations like Share are not allowed when building a custom filter",
      );
      expect(err("CountIf([Total] = 10)", mode)).toBe(
        "Aggregations like CountIf are not allowed when building a custom filter",
      );
      expect(err("DistinctIf([Total], [Tax] = 10)", mode)).toBe(
        "Aggregations like DistinctIf are not allowed when building a custom filter",
      );
      expect(err("SumIf([Total], [Tax] = 10)", mode)).toBe(
        "Aggregations like SumIf are not allowed when building a custom filter",
      );
      expect(err("Variance([Total])", mode)).toBe(
        "Aggregations like Variance are not allowed when building a custom filter",
      );
      expect(err("Percentile([Total], 0.9)", mode)).toBe(
        "Aggregations like Percentile are not allowed when building a custom filter",
      );
    });
    it.each([
      "isEmpty([Product → Title])",
      "isEmpty(lTrim([Product → Title]))",
      "isEmpty('AAA')",
      "isEmpty(lTrim('AAA'))",
      "notEmpty([Product → Title])",
      "notEmpty(lTrim([Product → Title]))",
      "notEmpty('AAA')",
      "notEmpty(lTrim('AAA'))",
    ])(
      "should accept a string expression in %s (metabase#55687)",
      (expression) => {
        expect(err(expression)).toBeUndefined();
      },
    );

    it.each([
      'year("a string")',
      'month("a string")',
      'day("a string")',
      'hour("a string")',
      'minute("a string")',
      'datetimeAdd("a string", 1, "day")',
      'datetimeDiff("a string", 1, "day")',
      "year(1)",
      "month(42)",
      "day(102)",
      "hour(140)",
      "minute(55)",
      'datetimeAdd(42, 1, "day")',
      'datetimeDiff(42, 1, "day")',
      "year(true)",
      "month(true)",
      "day(true)",
      "hour(true)",
      "minute(true)",
      'datetimeAdd(true, 1, "day")',
      'datetimeDiff(true, 1, "day")',
    ])(
      "should reject a non-temporal argument in %s (metabase#26512)",
      (expression) => {
        expect(err(expression)).toMatch(/^Types are incompatible/);
      },
    );

    it.each([
      "year([Created At])",
      'datetimeAdd([Created At], 1, "day")',
      'datetimeDiff([Created At], [Created At], "day")',
    ])("should accept a temporal argument in %s", (expression) => {
      expect(err(expression)).toBeUndefined();
    });
  });

  describe("diagnoseAndCompile", () => {
    function setup({ expression }: { expression: string }) {
      return diagnoseAndCompile({
        source: expression,
        query,
        stageIndex,
        expressionMode: "expression",
        availableColumns: Lib.expressionableColumns(query, stageIndex),
      });
    }

    it("should not throw", () => {
      const expression = "1";
      expect(() => setup({ expression })).not.toThrow();
    });

    it("should handle valid input", () => {
      const expression = "1 + 1";
      const result = setup({ expression });
      expect(result.error).toBeNull();
    });

    it("should handle invalid input", () => {
      const expression = "1+";
      const result = setup({ expression });
      expect(result.error?.message).toBe("Expected expression");
    });
  });
});
