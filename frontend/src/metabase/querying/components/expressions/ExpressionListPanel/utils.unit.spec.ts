import {
  COMMON_DATABASE_FEATURES,
  createMockDatabase,
} from "metabase-types/api/mocks";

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

function getRows({
  tab = "functions",
  search = "",
  ...opts
}: {
  tab?: ExpressionListTab;
  database?: typeof DATABASE | undefined;
  search?: string;
}): ExpressionListRow[] {
  const database = "database" in opts ? opts.database : DATABASE;
  return getExpressionListSections({ tab, database, search }).flatMap(
    (section) => section.blocks.flat(),
  );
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

  it("treats every function as supported without a database", () => {
    const rows = getRows({ database: undefined });

    expect(rows.length).toBeGreaterThan(0);
    expect(
      rows.every((row) => row.type === "function" && row.isSupported),
    ).toBe(true);
  });

  it("keeps a snippet that calls a function the database doesn't support, as unsupported", () => {
    const name = "Digits from text";

    expect(findRow(getRows({ tab: "snippets" }), name)).toMatchObject({
      isSupported: false,
    });
    expect(
      findRow(getRows({ tab: "snippets", database: REGEX_DATABASE }), name),
    ).toMatchObject({ isSupported: true });
  });

  it("finds an unsupported snippet by its name", () => {
    const rows = getRows({ tab: "snippets", search: "digits" });

    expect(rows).toEqual([
      expect.objectContaining({
        name: "Digits from text",
        isSupported: false,
      }),
    ]);
  });

  it("finds a snippet by a word of its description", () => {
    const rows = getRows({ tab: "snippets", search: "like 2026" });

    expect(rows.map((row) => row.name)).toEqual(["Year of a date"]);
  });

  it("gives no sections when nothing matches the search", () => {
    expect(
      getExpressionListSections({
        tab: "functions",
        database: DATABASE,
        search: "zzzz",
      }),
    ).toEqual([]);
  });
});

describe("getSnippetTemplate", () => {
  it("makes each column reference a field, with one field for a repeated reference", () => {
    expect(
      getSnippetTemplate(`case([Number 1] > [Number 2], [Number 1], 0)`),
    ).toBe("case(${[Number 1]} > ${[Number 2]}, ${[Number 1]}, 0)");
  });

  it("keeps brackets inside a string as text", () => {
    expect(getSnippetTemplate(`regexExtract([Text], "[0-9]+")`)).toBe(
      'regexExtract(${[Text]}, "[0-9]+")',
    );
    expect(getSnippetTemplate(`concat([Text], 'a [b]', "c \\" [d]")`)).toBe(
      `concat(\${[Text]}, 'a [b]', "c \\" [d]")`,
    );
  });
});
