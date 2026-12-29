import type { FilterOperator } from "../../types";

import { findOperators, getOperatorSuggestions } from "./operators";

const IS: FilterOperator = {
  operator: "=",
  displayName: "is",
  valueKind: "multi",
};
const IS_NOT: FilterOperator = {
  operator: "!=",
  displayName: "is not",
  valueKind: "multi",
};
const GREATER: FilterOperator = {
  operator: ">",
  displayName: "greater than",
  valueKind: "single",
};
const AT_LEAST: FilterOperator = {
  operator: ">=",
  displayName: "at least",
  valueKind: "single",
};
const IS_EMPTY: FilterOperator = {
  operator: "is-empty",
  displayName: "is empty",
  valueKind: "none",
};
const OPERATORS = [IS, IS_NOT, GREATER, AT_LEAST, IS_EMPTY];

describe("getOperatorSuggestions", () => {
  const groups = [[IS, IS_NOT], [GREATER, AT_LEAST], [IS_EMPTY]];

  it("keeps the matches in their groups and drops the empty groups", () => {
    const labels = getOperatorSuggestions(groups, "is").groups.map(({ rows }) =>
      rows.map(({ label }) => label),
    );
    expect(labels).toEqual([["is", "is not"], ["is empty"]]);
  });

  it("puts the best match first inside each group", () => {
    const labels = getOperatorSuggestions(
      [[IS_EMPTY, IS_NOT, IS]],
      "is",
    ).groups.map(({ rows }) => rows.map(({ label }) => label));
    expect(labels).toEqual([["is", "is empty", "is not"]]);
  });

  it("does not match operators by typos", () => {
    expect(getOperatorSuggestions(groups, "emtpy").groups).toEqual([]);
    expect(getOperatorSuggestions(groups, "grater").groups).toEqual([]);
  });

  it("shows a symbol key next to the label and no word key", () => {
    const hints = getOperatorSuggestions(groups, "")
      .groups.flatMap(({ rows }) => rows)
      .map((row) => (row.type === "item" ? row.hint : undefined));
    expect(hints).toEqual(["=", "!=", ">", ">=", undefined]);
  });

  it("marks the operator of the edited pill as active", () => {
    const active = getOperatorSuggestions(groups, "", IS_NOT)
      .groups.flatMap(({ rows }) => rows)
      .filter((row) => row.type === "item" && row.isActive)
      .map((row) => row.label);
    expect(active).toEqual(["is not"]);
  });
});

describe("findOperators", () => {
  it("finds operators by label", () => {
    expect(findOperators(OPERATORS, "is")).toEqual([IS, IS_NOT, IS_EMPTY]);
  });

  it("finds operators by symbol", () => {
    expect(findOperators(OPERATORS, ">")).toEqual([GREATER, AT_LEAST]);
  });

  it("does not search word keys as symbols", () => {
    expect(findOperators(OPERATORS, "-")).toEqual([]);
  });
});

describe("getOperatorSuggestions exact match", () => {
  const findExactOperator = (query: string) =>
    getOperatorSuggestions([OPERATORS], query).exact?.operator ?? null;

  it.each<[string, FilterOperator]>([
    [">", GREATER],
    [" > ", GREATER],
    [">=", AT_LEAST],
    [" >= ", AT_LEAST],
  ])(
    "picks the symbol %j even when it starts another one",
    (query, operator) => {
      expect(findExactOperator(query)).toBe(operator);
    },
  );

  it("does not pick a word key", () => {
    expect(findExactOperator("is-empty")).toBeNull();
  });

  it("picks a label that starts no other label", () => {
    expect(findExactOperator("is not")).toBe(IS_NOT);
  });

  it("does not pick a label that starts another one", () => {
    expect(findExactOperator("is")).toBeNull();
  });
});

describe("operators with a menu label", () => {
  const BEFORE: FilterOperator = {
    operator: "before",
    displayName: "before",
    menuLabel: "Before…",
    valueKind: "single",
  };
  const TODAY: FilterOperator = {
    operator: "today",
    displayName: "is today",
    menuLabel: "Today",
    valueKind: "none",
  };

  it("lists the menu label instead of the display name", () => {
    const labels = getOperatorSuggestions([[BEFORE, TODAY]], "")
      .groups.flatMap(({ rows }) => rows)
      .map((row) => (row.type === "item" ? row.label : undefined));
    expect(labels).toEqual(["Before…", "Today"]);
  });

  it("finds operators by menu label and by display name", () => {
    expect(findOperators([BEFORE, TODAY], "tod")).toEqual([TODAY]);
    expect(findOperators([BEFORE, TODAY], "is to")).toEqual([TODAY]);
  });

  it("picks an operator typed as its display name", () => {
    expect(
      getOperatorSuggestions([[BEFORE, TODAY]], "before").exact?.operator,
    ).toBe(BEFORE);
  });
});
