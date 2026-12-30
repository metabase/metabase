import type { DatabaseFeature } from "metabase-types/api";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { complete } from "./__support__";
import { type Options, suggestFunctions } from "./functions";

describe("suggestFunctions", () => {
  function setup({
    expressionMode = "expression",
    features = undefined,
  }: Partial<Options> & {
    features?: DatabaseFeature[];
  }) {
    const source = suggestFunctions({
      expressionMode,
      database: createSampleDatabase({ features }),
    });

    return function (doc: string) {
      return complete(source, doc);
    };
  }

  const RESULTS = {
    from: 0,
    to: 4,
    options: [
      {
        label: "concat",
        displayLabel: "concat",
        matches: [[0, 3]],
        type: "function",
        icon: "function",
        apply: expect.any(Function),
      },
      {
        label: "contains",
        displayLabel: "contains",
        matches: [
          [0, 2],
          [6, 6],
        ],
        icon: "function",
        type: "function",
        apply: expect.any(Function),
      },
      {
        label: "second",
        displayLabel: "second",
        matches: [[2, 4]],
        type: "function",
        icon: "function",
        apply: expect.any(Function),
      },
      {
        label: "doesNotContain",
        displayLabel: "doesNotContain",
        matches: [
          [1, 1],
          [4, 5],
          [7, 9],
          [13, 13],
        ],
        type: "function",
        icon: "function",
        apply: expect.any(Function),
      },
      {
        apply: expect.any(Function),
        displayLabel: "coalesce",
        icon: "function",
        label: "coalesce",
        matches: [
          [0, 1],
          [6, 6],
        ],
        type: "function",
      },
      {
        apply: expect.any(Function),
        displayLabel: "month",
        icon: "function",
        label: "month",
        matches: [[1, 2]],
        type: "function",
      },
      {
        apply: expect.any(Function),
        displayLabel: "monthName",
        icon: "function",
        label: "monthName",
        matches: [
          [1, 2],
          [5, 5],
        ],
        type: "function",
      },
    ],
  };

  const RESULTS_NO_TEMPLATE = {
    ...RESULTS,
    options: RESULTS.options.map((option) => ({
      ...option,
      apply: undefined,
    })),
  };

  describe("expressionMode = expression", () => {
    const expressionMode = "expression";

    it("should suggest functions", () => {
      const completer = setup({ expressionMode });
      const results = completer("conc|");
      expect(results).toEqual(RESULTS);
    });

    it("should suggest functions, inside a word", () => {
      const completer = setup({ expressionMode });
      const results = completer("con|c");
      expect(results).toEqual(RESULTS);
    });

    it("should suggest functions, before parenthesis", () => {
      const cases = [
        "conc|(",
        "con|c(",
        "conc|()",
        "con|c()",
        "conc|([Foo]",
        "con|c([Foo]",
        "conc|([Foo])",
        "con|c([Foo])",
        "conc| (",
        "con|c (",
        "conc| ()",
        "con|c ()",
        "conc| ([Foo]",
        "con|c ([Foo]",
        "conc| ([Foo])",
        "con|c ([Foo])",
      ];
      for (const doc of cases) {
        const completer = setup({ expressionMode });
        const results = completer(doc);
        expect(results).toEqual(RESULTS_NO_TEMPLATE);
      }
    });

    it("should not suggest offset", async () => {
      const completer = setup({ expressionMode });
      const results = await completer("offse|");
      const options = results?.options.filter(
        (option) => option.label === "offset",
      );
      expect(options).toEqual([]);
    });

    it("should suggest case", async () => {
      const completer = setup({ expressionMode });
      const results = await completer("cas|");
      const options = results?.options.filter(
        (option) => option.label === "case",
      );
      expect(options).toEqual([
        {
          label: "case",
          displayLabel: "case",
          matches: [[0, 2]],
          type: "function",
          icon: "function",
          apply: expect.any(Function),
        },
      ]);
    });

    it("should not suggest unsupported functions", async () => {
      const completer = setup({
        expressionMode,
        features: [],
      });
      const results = await completer("rege|");
      expect(
        results?.options.find((option) => option.label === "regexExtract"),
      ).toBe(undefined);
    });

    it("should suggest supported functions", async () => {
      const completer = setup({
        expressionMode,
        features: ["regex"],
      });
      const results = await completer("rege|");
      expect(
        results?.options.find((option) => option.label === "regexExtract"),
      ).toEqual({
        label: "regexExtract",
        displayLabel: "regexExtract",
        matches: [[0, 3]],
        icon: "function",
        type: "function",
        apply: expect.any(Function),
      });
    });
  });

  describe("with code assistance", () => {
    async function getOptions(doc: string) {
      const source = suggestFunctions({
        expressionMode: "expression",
        database: createSampleDatabase(),
        hasCodeAssistance: true,
      });
      const result = await complete(source, doc);
      return result?.options ?? [];
    }

    it("should suggest a function by its alias", async () => {
      const [first] = await getOptions("ifnull|");
      expect(first).toMatchObject({
        label: "coalesce",
        matchedAlias: "ifnull",
      });
    });

    it("should suggest a function by the start of its alias", async () => {
      expect(await getOptions("ifnu|")).toContainEqual(
        expect.objectContaining({ label: "coalesce", matchedAlias: "ifnull" }),
      );
    });

    it("should put the functions whose name starts with the word before alias matches", async () => {
      const labels = (await getOptions("len|")).map((option) => option.label);
      expect(labels[0]).toBe("length");
    });

    it("should not suggest functions that the database cannot run", async () => {
      const source = suggestFunctions({
        expressionMode: "expression",
        database: createSampleDatabase({ features: [] }),
        hasCodeAssistance: true,
      });
      const result = await complete(source, "datediff|");
      const labels = result?.options.map((option) => option.label);
      expect(labels).not.toContain("datetimeDiff");
    });
  });

  describe("expressionMode = aggregation", () => {
    const expressionMode = "aggregation";

    it("should not suggest functions", () => {
      const completer = setup({ expressionMode });
      const results = completer("con|");
      expect(results).toEqual(null);
    });
  });

  describe("expressionMode = boolean", () => {
    const expressionMode = "filter";

    it("should suggest functions", () => {
      const completer = setup({ expressionMode });
      const results = completer("conc|");
      expect(results).toEqual(RESULTS);
    });

    it("should suggest functions, inside a word", () => {
      const completer = setup({ expressionMode });
      const results = completer("con|c");
      expect(results).toEqual(RESULTS);
    });

    it("should suggest functions, before parenthesis, inside a word", () => {
      const completer = setup({ expressionMode });
      const results = completer("con|c()");
      expect(results).toEqual(RESULTS_NO_TEMPLATE);
    });

    it("should suggest case for a single letter (metabase#16210)", async () => {
      const completer = setup({ expressionMode });
      const results = await completer("c|");
      const labels = results?.options.map((option) => option.label);
      expect(labels?.[0]).toBe("case");
    });

    it("should keep suggesting case after more letters are typed (metabase#16210)", async () => {
      const completer = setup({ expressionMode });
      const results = await completer("ca|");
      const labels = results?.options.map((option) => option.label);
      expect(labels).toContain("case");
    });
  });

  it("should complete functions whose name starts with the an operator name as a prefix (metabase#55686)", async () => {
    const completer = setup({ expressionMode: "expression" });
    const results = await completer("not|");
    expect(results?.options.map((result) => result.displayLabel)).toEqual([
      "notEmpty",
      "notIn",
      "notNull",
      "doesNotContain",
      "now",
      "intervalStartingFrom",
      "interval",
      "contains",
      "minute",
      "month",
      "length",
      "monthName",
    ]);
  });
});
