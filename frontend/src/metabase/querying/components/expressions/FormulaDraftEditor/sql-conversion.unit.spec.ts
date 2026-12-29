import {
  convertSqlToExpression,
  isLargeChange,
  looksLikeSql,
} from "./sql-conversion";

const COLUMN_NAMES = ["Discount", "Total", "Product → Category", "Created At"];

const DISCOUNT_CASE = `CASE WHEN discount IS NULL THEN 'No discount applied'
    WHEN discount >= 10 THEN 'Discount of ten dollars or more'
    ELSE 'Discount under ten dollars' END`;

describe("looksLikeSql", () => {
  it.each([
    DISCOUNT_CASE,
    "[Total] IS NOT NULL",
    "[Product → Category] LIKE 'Gadget%'",
    "[Total] <> 0",
    "CAST([Total] AS integer)",
    "discount in (1, 2)",
    "[Discount] NOT IN (1, 2)",
    "discount BETWEEN 1 AND 5",
  ])("detects SQL in %s", (source) => {
    expect(looksLikeSql(source)).toBe(true);
  });

  it.each([
    "[Total] * 2",
    'case(isNull([Discount]), "No discount", "Discount")',
    '[Product → Category] = "Case when it ends"',
    "[Select from] + 1",
    "in([Discount], 1, 2)",
    "[Total] > 1 AND in([Discount], 1, 2)",
    "between([Discount], 1, 5)",
  ])("finds no SQL in %s", (source) => {
    expect(looksLikeSql(source)).toBe(false);
  });
});

describe("convertSqlToExpression", () => {
  it("converts a CASE with bare column names", () => {
    expect(convertSqlToExpression(DISCOUNT_CASE, COLUMN_NAMES)).toBe(
      'case(isNull([Discount]), "No discount applied", [Discount] >= 10, "Discount of ten dollars or more", "Discount under ten dollars")',
    );
  });

  it.each([
    ["[Total] IS NOT NULL", "notNull([Total])"],
    [
      "product.category LIKE '%gadget%'",
      'contains([Product → Category], "gadget")',
    ],
    [
      "[Product → Category] NOT ILIKE 'Gad%'",
      'NOT startsWith([Product → Category], "Gad", "case-insensitive")',
    ],
    [
      "[Product → Category] IN ('Gadget', 'Widget')",
      'in([Product → Category], "Gadget", "Widget")',
    ],
    ["[Total] BETWEEN 10 AND 20", "between([Total], 10, 20)"],
    ["CAST([Total] AS bigint)", "integer([Total])"],
    ["[Total] <> 0", "[Total] != 0"],
    ["created_at > CURRENT_DATE", "[Created At] > today()"],
  ])("converts %s", (source, expected) => {
    expect(convertSqlToExpression(source, COLUMN_NAMES)).toBe(expected);
  });

  it.each(["total = NULL", "NULL != total", "discount <> null"])(
    "leaves the SQL comparison %s unchanged",
    (source) => {
      expect(convertSqlToExpression(source, COLUMN_NAMES)).toBe(source);
    },
  );

  it("keeps SQL keywords in texts and column names", () => {
    const source = "[Total] IS NULL OR [Product → Category] = 'x <> NULL'";

    expect(convertSqlToExpression(source, COLUMN_NAMES)).toBe(
      "isNull([Total]) OR [Product → Category] = 'x <> NULL'",
    );
  });

  it("keeps keywords and separators that are inside texts", () => {
    expect(
      convertSqlToExpression(
        "CASE WHEN [Total] > 10 THEN 'Then some' ELSE 'Something else, then' END",
        COLUMN_NAMES,
      ),
    ).toBe('case([Total] > 10, "Then some", "Something else, then")');
    expect(
      convertSqlToExpression(
        "[Product → Category] IN ('Gadget, new', 'Widget')",
        COLUMN_NAMES,
      ),
    ).toBe('in([Product → Category], "Gadget, new", "Widget")');
    expect(
      convertSqlToExpression(
        "[Product → Category] || ' || ' || [Total]",
        COLUMN_NAMES,
      ),
    ).toBe('concat([Product → Category], " || ", [Total])');
  });

  it("converts a CASE branch that concatenates texts and columns", () => {
    expect(
      convertSqlToExpression(
        "CASE WHEN discount IS NULL THEN 'USD ' || total || ' due' ELSE 'none' END",
        COLUMN_NAMES,
      ),
    ).toBe('case(isNull([Discount]), concat("USD ", [Total], " due"), "none")');
  });

  it("unescapes doubled apostrophes in texts", () => {
    expect(
      convertSqlToExpression(
        "CASE WHEN [Total] > 10 THEN 'O''Reilly' ELSE 'Other' END",
        COLUMN_NAMES,
      ),
    ).toBe('case([Total] > 10, "O\'Reilly", "Other")');
    expect(
      convertSqlToExpression(
        "[Product → Category] IN ('O''Reilly', 'Widget')",
        COLUMN_NAMES,
      ),
    ).toBe('in([Product → Category], "O\'Reilly", "Widget")');
  });

  it("keeps an ILIKE without a wildcard, since = is case-sensitive", () => {
    const source = "[Product → Category] ILIKE 'gAdGeT'";

    expect(convertSqlToExpression(source, COLUMN_NAMES)).toBe(source);
  });

  it("matches a qualified name only to the column of that table", () => {
    const columnNames = ["ID", "Discount", "Products → ID"];

    expect(convertSqlToExpression("products.id IS NULL", columnNames)).toBe(
      "isNull([Products → ID])",
    );
    expect(
      convertSqlToExpression("products.id IS NULL", ["ID", "Discount"]),
    ).toBe("isNull(products.id)");
  });

  it("doesn't match a qualified name to a column whose name only has the same words", () => {
    expect(
      convertSqlToExpression("products.id IS NULL", ["ID", "Products ID"]),
    ).toBe("isNull(products.id)");
    expect(convertSqlToExpression("created.at IS NULL", COLUMN_NAMES)).toBe(
      "isNull(created.at)",
    );
    expect(
      convertSqlToExpression("products.id = products_id", [
        "Products ID",
        "Products → ID",
      ]),
    ).toBe("[Products → ID] = [Products ID]");
  });

  it("keeps a bare name that two columns share", () => {
    expect(
      convertSqlToExpression("product_id IS NULL", [
        "Product ID",
        "Product_ID",
      ]),
    ).toBe("isNull(product_id)");
  });

  it("doesn't match the content of a short text to a column", () => {
    expect(
      convertSqlToExpression("discount IS NULL OR 'x' = 'y'", [
        "Discount",
        "X",
      ]),
    ).toBe("isNull([Discount]) OR 'x' = 'y'");
  });

  it("keeps a LIKE pattern that has no matching function", () => {
    const source = "[Product → Category] LIKE 'G_dget'";

    expect(convertSqlToExpression(source, COLUMN_NAMES)).toBe(source);
  });

  it("keeps a bare name that is not a column", () => {
    expect(convertSqlToExpression("price IS NULL", COLUMN_NAMES)).toBe(
      "isNull(price)",
    );
  });
});

describe("isLargeChange", () => {
  it("is a large change when the conversion rewrites much of a long formula", () => {
    const converted = convertSqlToExpression(DISCOUNT_CASE, COLUMN_NAMES);

    expect(isLargeChange(DISCOUNT_CASE, converted)).toBe(true);
  });

  it("is not a large change for a short formula", () => {
    expect(isLargeChange("discount IS NULL", "isNull([Discount])")).toBe(false);
  });

  it("is not a large change when only a small part of a long formula changes", () => {
    const before = `${"[Total] + ".repeat(15)}[Total] <> 0`;
    const after = `${"[Total] + ".repeat(15)}[Total] != 0`;

    expect(isLargeChange(before, after)).toBe(false);
  });
});
