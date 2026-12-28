import { findExact, findMatches } from "./search";

describe("findMatches", () => {
  const terms = (text: string) => [text];
  const find = (labels: string[], query: string, isFuzzy = false) =>
    findMatches(labels, terms, query, { isFuzzy });

  it("keeps all items for an empty query", () => {
    expect(find(["Total", "ID"], " ")).toEqual(["Total", "ID"]);
  });

  it("ranks the exact label, a label prefix, a word prefix, then any other match", () => {
    expect(
      find(["Subtotal", "Total Tax", "Tax Total", "Total"], " TOTAL "),
    ).toEqual(["Total", "Total Tax", "Tax Total", "Subtotal"]);
  });

  it("keeps the order of matches with the same rank", () => {
    expect(find(["Created At", "Created", "ID"], "cre")).toEqual([
      "Created At",
      "Created",
    ]);
  });

  it("ranks an item by its best term", () => {
    const items = [
      { label: "Before…", name: "before" },
      { label: "On or before", name: "on or before" },
      { label: "Is before", name: "before" },
    ];
    expect(
      findMatches(items, ({ label, name }) => [label, name], "before").map(
        ({ label }) => label,
      ),
    ).toEqual(["Before…", "Is before", "On or before"]);
  });

  it("does not match abbreviations and typos unless fuzzy", () => {
    expect(find(["Email", "Lifetime Value"], "emial")).toEqual([]);
    expect(find(["Email", "Lifetime Value"], "ltv")).toEqual([]);
  });

  it.each<[string, string]>([
    ["ltv", "Lifetime Value"],
    ["lv", "Lifetime Value"],
    ["aov", "Average Order Value"],
    ["pid", "Product ID"],
    ["p id", "Product ID"],
    ["x𠮷y", "x𠮷 y"],
  ])("finds an abbreviation %j of %j", (query, label) => {
    expect(find([label], query, true)).toEqual([label]);
  });

  it.each<[string, string]>([
    ["lt", "Lifetime Value"],
    ["ao", "Average Order Value"],
    ["tl", "Total"],
  ])("finds no abbreviation %j of %j", (query, label) => {
    expect(find([label], query, true)).toEqual([]);
  });

  it.each<[string, string]>([
    ["emial", "Email"],
    ["emial", "Customer Email"],
    ["crated at", "Product Created At"],
    ["pirce", "Price"],
    ["adress", "Address"],
    ["catgory", "Category"],
    ["catgry", "Category"],
    ["crated at", "Created At"],
    ["lifetime vlaue", "Lifetime Value"],
    ["adddresss", "Address"],
    ["sbscrption", "Subscription"],
  ])("finds %j as a typo of %j", (query, label) => {
    expect(find([label], query, true)).toEqual([label]);
  });

  it.each<[string, string]>([
    ["em", "Ean"],
    ["emial", "Lifetime Value"],
    ["xyz", "Tax"],
    ["customer emial", "Customer Name"],
  ])("finds no typo %j of %j", (query, label) => {
    expect(find([label], query, true)).toEqual([]);
  });

  it("puts the closest typo first", () => {
    expect(find(["Created At", "Rating"], "rate", true)).toEqual([
      "Rating",
      "Created At",
    ]);
  });

  it("ranks abbreviations and then typos after other matches", () => {
    expect(find(["User ID", "Product ID"], "pid", true)).toEqual([
      "Product ID",
      "User ID",
    ]);
    expect(find(["Lifetime Value", "Saltv"], "ltv", true)).toEqual([
      "Saltv",
      "Lifetime Value",
    ]);
    expect(find(["Title", "Total Value", "Value total"], "tv", true)).toEqual([
      "Total Value",
    ]);
    expect(find(["Tile", "Item Count", "Title"], "titl", true)).toEqual([
      "Title",
      "Tile",
    ]);
    expect(find(["Lifetime Value", "Ltv Score", "Litv"], "ltv", true)).toEqual([
      "Ltv Score",
      "Lifetime Value",
      "Litv",
    ]);
  });
});

describe("findExact", () => {
  const label = (text: string) => text;

  it("finds the item whose label is the query", () => {
    expect(findExact(["ID", "Total"], label, " total ")).toBe("Total");
  });

  it("finds nothing when the query starts another label too", () => {
    expect(findExact(["Created", "Created At"], label, "created")).toBeNull();
  });

  it("finds nothing when two items have the label", () => {
    expect(
      findExact(["Created At", "Created At"], label, "created at"),
    ).toBeNull();
  });

  it("finds nothing for an empty query", () => {
    expect(findExact(["ID"], label, " ")).toBeNull();
  });
});
