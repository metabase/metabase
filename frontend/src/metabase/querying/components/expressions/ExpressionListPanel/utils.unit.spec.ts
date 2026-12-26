import {
  getFunctionSummary,
  getShortSummary,
} from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";
import {
  COMMON_DATABASE_FEATURES,
  createMockDatabase,
} from "metabase-types/api/mocks";

import { getFunctionGroups } from "./content";
import {
  type ExpressionListRow,
  type ExpressionListTab,
  getExpressionListSections,
  getSnippetTemplate,
} from "./utils";

const DATABASE = createMockDatabase({ features: COMMON_DATABASE_FEATURES });

const REGEX_DATABASE = createMockDatabase({
  features: [...COMMON_DATABASE_FEATURES, "regex"],
});

const OFFSET_DATABASE = createMockDatabase({
  features: [...COMMON_DATABASE_FEATURES, "window-functions/offset"],
});

function getRows({
  expressionMode = "expression",
  tab = "functions",
  search = "",
  database = DATABASE,
}: {
  expressionMode?: Lib.ExpressionMode;
  tab?: ExpressionListTab;
  database?: typeof DATABASE;
  search?: string;
}): ExpressionListRow[] {
  return getExpressionListSections({
    expressionMode,
    tab,
    database,
    search,
  }).flatMap((section) => section.blocks.flat());
}

function findRow(rows: ExpressionListRow[], name: string) {
  return rows.find((row) => row.name === name);
}

describe("getExpressionListSections", () => {
  it("finds a function by its name", () => {
    const names = getRows({ search: "coalesce" }).map((row) => row.name);

    expect(names[0]).toBe("coalesce");
  });

  it("finds a function by its alias and keeps the alias that matched", () => {
    const rows = getRows({ search: "ifnull" });

    expect(rows).toEqual([
      expect.objectContaining({ name: "coalesce", matchedAlias: "ifnull" }),
    ]);
  });

  it("keeps a function that the database doesn't support, as unsupported", () => {
    expect(findRow(getRows({}), "regex-match-first")).toMatchObject({
      isSupported: false,
    });
    expect(
      findRow(getRows({ database: REGEX_DATABASE }), "regex-match-first"),
    ).toMatchObject({ isSupported: true });
  });

  it.each(["iif", "ternary"])(
    "finds the if function by its alias %s",
    (alias) => {
      expect(getRows({ search: alias })).toContainEqual(
        expect.objectContaining({ name: "if", matchedAlias: alias }),
      );
    },
  );

  it("finds a function by a word of its summary", () => {
    const names = getRows({ search: "logarithm" }).map((row) => row.name);

    expect(names).toEqual(["log"]);
  });

  it("hides a snippet that calls a function the database doesn't support", () => {
    const name = "Digits from text";

    expect(findRow(getRows({ tab: "snippets" }), name)).toBeUndefined();
    expect(
      findRow(getRows({ tab: "snippets", database: REGEX_DATABASE }), name),
    ).toBeDefined();
  });

  it("doesn't find a snippet that the database doesn't support by its name", () => {
    expect(getRows({ tab: "snippets", search: "digits" })).toEqual([]);
    expect(
      getRows({ tab: "snippets", search: "digits", database: REGEX_DATABASE }),
    ).toEqual([expect.objectContaining({ name: "Digits from text" })]);
  });

  it("finds a snippet by a word of its description", () => {
    const rows = getRows({ tab: "snippets", search: "like 2026" });

    expect(rows.map((row) => row.name)).toEqual(["Year of a date"]);
  });

  it("lists conditions for a filter and aggregations for a summary as the snippets", () => {
    const filterRows = getRows({ expressionMode: "filter", tab: "snippets" });
    const summaryRows = getRows({
      expressionMode: "aggregation",
      tab: "snippets",
    });

    expect(findRow(filterRows, "Dates in a given year")).toBeDefined();
    expect(findRow(filterRows, "Multiply two columns")).toBeUndefined();
    expect(findRow(summaryRows, "Total of a column")).toBeDefined();
    expect(findRow(summaryRows, "sum")).toMatchObject({ type: "function" });
    expect(findRow(summaryRows, "Multiply two columns")).toBeUndefined();
  });

  it("lists the same functions in a filter and a summary, and the aggregation functions only under Aggregations", () => {
    const filterRows = getRows({ expressionMode: "filter" });
    const summaryRows = getRows({ expressionMode: "aggregation" });

    expect(findRow(filterRows, "contains")).toBeDefined();
    expect(summaryRows.map((row) => row.name)).toEqual(
      filterRows.map((row) => row.name),
    );
    expect(findRow(summaryRows, "sum")).toBeUndefined();
  });

  it("finds aggregation functions and examples together, by name or description", () => {
    const names = getRows({
      expressionMode: "aggregation",
      tab: "snippets",
      search: "average",
    }).map((row) => row.name);

    expect(names).toEqual(["Average for matching rows", "avg", "var"]);
  });

  it("hides a summary example that needs an unsupported function, and keeps the function as unsupported", () => {
    const name = "Previous period's total";
    const rows = getRows({ expressionMode: "aggregation", tab: "snippets" });

    expect(findRow(rows, name)).toBeUndefined();
    expect(findRow(rows, "offset")).toMatchObject({ isSupported: false });
    expect(
      findRow(
        getRows({
          expressionMode: "aggregation",
          tab: "snippets",
          database: OFFSET_DATABASE,
        }),
        name,
      ),
    ).toBeDefined();
  });

  it("gives no sections when nothing matches the search", () => {
    expect(
      getExpressionListSections({
        expressionMode: "expression",
        tab: "functions",
        database: DATABASE,
        search: "zzzz",
      }),
    ).toEqual([]);
  });
});

describe("getFunctionGroups", () => {
  it("has short copy for every function in the list, not the description fallback", () => {
    const options = { database: DATABASE };
    const names = getFunctionGroups().flatMap((group) => group.blocks.flat());
    const withoutShortCopy = names.filter(
      (name) =>
        getShortSummary(name, options) === getFunctionSummary(name, options),
    );

    expect(names.length).toBeGreaterThan(0);
    expect(withoutShortCopy).toEqual([]);
  });
});

describe("getSnippetTemplate", () => {
  it("makes each column reference a field, with one field for a repeated reference", () => {
    expect(
      getSnippetTemplate(`case([Number 1] > [Number 2], [Number 1], 0)`),
    ).toBe("case(${[Number 1]} > ${[Number 2]}, ${[Number 1]}, 0)${}");
  });

  it("ends with an empty field, except right after a column", () => {
    expect(getSnippetTemplate("Count()")).toBe("Count()${}");
    expect(getSnippetTemplate("[Number 1] * [Number 2]")).toBe(
      "${[Number 1]} * ${[Number 2]}",
    );
  });

  it("keeps brackets inside a string as text", () => {
    expect(getSnippetTemplate(`regexExtract([Text], "[0-9]+")`)).toBe(
      'regexExtract(${[Text]}, "[0-9]+")${}',
    );
    expect(getSnippetTemplate(`concat([Text], 'a [b]', "c \\" [d]")`)).toBe(
      `concat(\${[Text]}, 'a [b]', "c \\" [d]")\${}`,
    );
  });
});
